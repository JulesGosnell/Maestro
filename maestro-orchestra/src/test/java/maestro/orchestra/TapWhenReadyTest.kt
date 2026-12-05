package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.DeviceInfo
import maestro.Driver
import maestro.Maestro
import maestro.MaestroException
import maestro.Point
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.js.RhinoJsEngine
import maestro.orchestra.yaml.YamlCommandReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

/** tapWhenReady: wait for the element to be ready, tap it exactly once, then wait for the result. */
class TapWhenReadyTest {

    /** [screen] answers each read from how many reads and taps there have been. */
    private class Phone(val mock: Driver, val screen: (reads: Int, taps: Int) -> TreeNode) : Driver by mock {
        var reads = 0
        val taps = mutableListOf<Point>()
        val longPresses = mutableListOf<Point>()
        var readsAtTap = 0
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 390, 844, 390, 844)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode = screen(++reads, taps.size + longPresses.size)
        var settledAtRead = 0
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
            settledAtRead = reads
            return null
        }
        override fun tap(point: Point) { taps += point; readsAtTap = reads }
        override fun longPress(point: Point) { longPresses += point }
    }

    private fun node(id: String, y: Int = 100, enabled: Boolean = true) = TreeNode(
        attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,$y][100,${y + 50}]", "enabled" to "$enabled"),
        enabled = enabled,
    )

    private fun screen(vararg nodes: TreeNode) =
        TreeNode(attributes = mutableMapOf("bounds" to "[0,0][390,844]"), children = nodes.toList())

    private fun phone(screen: (reads: Int, taps: Int) -> TreeNode) = Phone(mockk(relaxed = true), screen)

    private val quiz = ElementSelector(idRegex = "quiz")
    private val review = Condition(visible = ElementSelector(idRegex = "review"))
    private fun tap(then: Condition? = null, longPress: Boolean = false) =
        TapWhenReadyCommand(selector = quiz, timeout = "400", then = then, longPress = longPress)

    /** The failure's message, or null when the flow passed. */
    private fun run(phone: Phone, command: Command): String? {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(phone),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        val passed = runBlocking { orchestra.runFlow(listOf(MaestroCommand(command))) }
        assertThat(passed).isEqualTo(failure == null)
        failure?.let { assertThat(it).isInstanceOf(MaestroException.AssertionFailure::class.java) }
        return failure?.message
    }

    @Test
    fun `waits until it stops moving, then taps its latest position once, straight after the last read`() {
        val phone = phone { reads, _ -> screen(node("quiz", y = minOf(reads, 4) * 100)) }
        assertThat(run(phone, tap())).isNull()
        assertThat(phone.taps).containsExactly(Point(50, 425))
        assertThat(phone.readsAtTap).isEqualTo(6)
    }

    @Test
    fun `a sheet that still slides in drops touches - the tap waits for the screen to settle, then reads again`() {
        lateinit var sheet: Phone
        // the button reports its final position from the first read; only a tap after a settle is taken
        sheet = phone { _, taps -> if (taps == 1 && sheet.settledAtRead > 0) screen(node("review")) else screen(node("quiz")) }
        assertThat(run(sheet, tap(then = review))).isNull()
        assertThat(sheet.taps).hasSize(1)
        assertThat(sheet.readsAtTap).isEqualTo(sheet.settledAtRead + 1)
    }

    @Test
    fun `waits until it is enabled`() {
        val phone = phone { reads, _ -> screen(node("quiz", enabled = reads > 5)) }
        assertThat(run(phone, tap())).isNull()
        assertThat(phone.taps).hasSize(1)
        assertThat(phone.readsAtTap).isAtLeast(6)
    }

    @Test
    fun `an element that never comes is red, and nothing is tapped`() {
        val phone = phone { _, _ -> screen(node("other")) }
        assertThat(run(phone, tap())).contains("Never ready to tap")
        assertThat(phone.taps).isEmpty()
    }

    @Test
    fun `an element that never stops moving is red, and nothing is tapped`() {
        val phone = phone { reads, _ -> screen(node("quiz", y = if (reads % 2 == 0) 100 else 300)) }
        assertThat(run(phone, tap())).contains("not still yet")
        assertThat(phone.taps).isEmpty()
    }

    @Test
    fun `the result appears after the tap - passes on one tap`() {
        val phone = phone { _, taps -> if (taps == 0) screen(node("quiz")) else screen(node("review")) }
        assertThat(run(phone, tap(then = review))).isNull()
        assertThat(phone.taps).hasSize(1)
    }

    @Test
    fun `a result that shows only on the first read after the tap still counts`() {
        lateinit var toast: Phone
        toast = phone { reads, taps -> if (taps == 1 && reads == toast.readsAtTap + 1) screen(node("review")) else screen(node("quiz")) }
        assertThat(run(toast, tap(then = review))).isNull()
        assertThat(toast.taps).hasSize(1)
    }

    /** One look at a still element, on a fake clock where each read takes [readMs]. */
    private fun lookAt(foundFromRead: Int, readMs: Long, timeoutMs: Long): Pair<ReadyWait.Outcome, Int> {
        var clock = 0L
        var reads = 0
        val element = maestro.UiElement(node("quiz"), maestro.Bounds(0, 100, 100, 50))
        val outcome = ReadyWait { clock }.await(timeoutMs, needsEnabled = true) {
            clock += readMs
            if (++reads >= foundFromRead) element else null
        }
        return outcome to reads
    }

    @Test
    fun `first seen as the time runs out - one more read decides it`() {
        val (outcome, reads) = lookAt(foundFromRead = 3, readMs = 100, timeoutMs = 300)
        assertThat(outcome).isInstanceOf(ReadyWait.Ready::class.java)
        assertThat(reads).isEqualTo(5)
        assertThat(lookAt(foundFromRead = 4, readMs = 100, timeoutMs = 300).first).isInstanceOf(ReadyWait.NotReady::class.java)
    }

    @Test
    fun `the result never comes - red after ONE tap, saying where it tapped and where the element went`() {
        val phone = phone { _, taps -> screen(node("quiz", y = if (taps == 0) 100 else 300)) }
        val message = run(phone, tap(then = review))
        assertThat(message).contains("the result never came")
        assertThat(message).contains("tapped: ${Point(50, 125)}")
        assertThat(message).contains("y=300")
        assertThat(phone.taps).hasSize(1)
    }

    @Test
    fun `the tap took the app elsewhere - the failure names the screen it landed on and what is at the tap point`() {
        // A22, run 47482839347: card-training was read and tapped, and My Payslips opened.
        val payslips = TreeNode(attributes = mutableMapOf("text" to "My Payslips", "bounds" to "[0,20][390,60]"))
        val phone = phone { _, taps -> if (taps == 0) screen(node("quiz")) else screen(payslips, node("payslips-card", y = 100)) }
        val message = run(phone, tap(then = review))!!
        assertThat(message).contains("at the tap point straight after the tap: payslips-card")
        assertThat(message).contains("the screen shows [\"My Payslips\", payslips-card]")
        assertThat(phone.taps).hasSize(1)
    }

    @Test
    fun `a result that was already there proves nothing - red before any tap`() {
        val phone = phone { _, _ -> screen(node("quiz"), node("review")) }
        assertThat(run(phone, tap(then = review))).contains("already there before the tap")
        assertThat(phone.taps).isEmpty()
    }

    @Test
    fun `notVisible as the result - needs it there before and gone after`() {
        val gone = Condition(notVisible = ElementSelector(idRegex = "dialog"))
        val closes = phone { _, taps -> if (taps == 0) screen(node("quiz"), node("dialog")) else screen(node("quiz")) }
        assertThat(run(closes, tap(then = gone))).isNull()
        val neverThere = phone { _, _ -> screen(node("quiz")) }
        assertThat(run(neverThere, tap(then = gone))).contains("already there before the tap")
        assertThat(neverThere.taps).isEmpty()
    }

    @Test
    fun `long press`() {
        val phone = phone { _, _ -> screen(node("quiz")) }
        assertThat(run(phone, tap(longPress = true))).isNull()
        assertThat(phone.longPresses).hasSize(1)
        assertThat(phone.taps).isEmpty()
    }

    private fun parse(body: String): List<Command> {
        val file = Files.createTempFile("tap-when-ready", ".yaml")
        Files.writeString(file, "appId: com.example\n---\n$body\n")
        return YamlCommandReader.readCommands(file).mapNotNull { it.asCommand() }.filterIsInstance<TapWhenReadyCommand>()
    }

    @Test
    fun `yaml - defaults, selector fields, timeout and then`() {
        assertThat(parse("- tapWhenReady: \"Save\"")).containsExactly(TapWhenReadyCommand(ElementSelector(textRegex = "Save")))
        assertThat(parse("- longPressWhenReady:\n    id: quiz\n    enabled: true\n    timeout: 5000\n    then:\n      visible:\n        id: review")).containsExactly(
            TapWhenReadyCommand(
                selector = ElementSelector(idRegex = "quiz", enabled = true),
                timeout = "5000",
                then = review,
                longPress = true,
            )
        )
        assertThat(TapWhenReadyCommand(quiz).timeoutMs()).isEqualTo(120_000L)
    }

    @Test
    fun `yaml - options that would repeat or relax the tap are refused`() {
        assertThrows<Exception> { parse("- tapWhenReady:\n    id: quiz\n    retryTapIfNoChange: true") }
        assertThrows<Exception> { parse("- tapWhenReady:\n    id: quiz\n    optional: true") }
        assertThrows<Exception> { parse("- tapWhenReady:\n    timeout: 5000") }
        assertThrows<Exception> { parse("- tapWhenReady:\n    id: quiz\n    then: {}") }
        assertThrows<Exception> { parse("- tapWhenReady:\n    id: quiz\n    misspelt: 1") }
    }
}
