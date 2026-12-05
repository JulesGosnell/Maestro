package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.Bounds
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

/** `swipe: { from, start, end }`: the percentages are of the element (artha run 47522555328). */
class ElementSwipeTest {

    /** Records the driver's own swipe points, in the driver's units. */
    private class Phone(val mock: Driver, val platform: Platform, val w: Int, val h: Int, val screen: TreeNode) : Driver by mock {
        val swipes = mutableListOf<Pair<Point, Point>>()
        override fun deviceInfo() = DeviceInfo(platform, w, h, w, h)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = screen
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        override fun swipe(start: Point, end: Point, durationMs: Long) { swipes += start to end }
    }

    private fun screen(w: Int, h: Int, pad: String) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][$w,$h]"),
        children = listOf(TreeNode(attributes = mutableMapOf("resource-id" to "signature-canvas", "bounds" to pad))),
    )

    private fun flow(yaml: String): List<MaestroCommand> {
        val f = Files.createTempFile("swipe", ".yaml")
        Files.writeString(f, "appId: x\n---\n$yaml\n")
        return YamlCommandReader.readCommands(f)
    }

    private fun run(phone: Phone, yaml: String): Throwable? {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(phone), lookupTimeoutMs = 300L, optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        runBlocking { orchestra.runFlow(flow(yaml).filter { it.applyConfigurationCommand == null }) }
        return failure
    }

    private val stroke = "- swipe:\n    from:\n      id: signature-canvas\n    start: \"0%,50%\"\n    end: \"100%,50%\""

    @Test
    fun `iOS points - 100 percent ends on the last point INSIDE the pad, the run 47522555328 pad`() {
        // pad [24,487][350,637] on a 375 x 812 iPhone: the old from+direction stroke ended at x=351
        val phone = Phone(mockk(relaxed = true), Platform.IOS, 375, 812, screen(375, 812, "[24,487][350,637]"))
        assertThat(run(phone, stroke)).isNull()
        assertThat(phone.swipes).containsExactly(Point(24, 561) to Point(349, 561))
    }

    @Test
    fun `Android pixels - the same stroke in the driver's pixel units`() {
        val phone = Phone(mockk(relaxed = true), Platform.ANDROID, 1080, 2400, screen(1080, 2400, "[72,1400][1008,1800]"))
        assertThat(run(phone, stroke)).isNull()
        assertThat(phone.swipes).containsExactly(Point(72, 1599) to Point(1007, 1599))
    }

    @Test
    fun `a pad partly scrolled off screen - the points fall on the part that is on screen`() {
        val phone = Phone(mockk(relaxed = true), Platform.IOS, 375, 812, screen(375, 812, "[24,700][350,900]"))
        assertThat(run(phone, "- swipe:\n    from:\n      id: signature-canvas\n    start: \"10%,100%\"\n    end: \"90%,100%\"")).isNull()
        val (from, to) = phone.swipes.single()
        assertThat(from.y).isEqualTo(811)
        assertThat(to.y).isEqualTo(811)
    }

    @Test
    fun `too little of it to swipe inside - red, and nothing is swiped`() {
        // (an element mostly OFF screen is not found at all: Maestro's lookup already drops it)
        val phone = Phone(mockk(relaxed = true), Platform.IOS, 375, 812, screen(375, 812, "[24,500][350,502]"))
        val e = run(phone, stroke)
        assertThat(e).isInstanceOf(MaestroException.AssertionFailure::class.java)
        assertThat(e!!.message).contains("only 326 x 2 of it is on screen")
        assertThat(phone.swipes).isEmpty()
    }

    @Test
    fun `yaml - from with start and end becomes an inside-the-element swipe, from with direction is unchanged`() {
        val inside = flow(stroke).mapNotNull { it.swipeCommand }.single()
        assertThat(inside.elementSelector?.idRegex).isEqualTo("signature-canvas")
        assertThat(inside.startRelative).isEqualTo("0%,50%")
        assertThat(inside.direction).isNull()
        val directional = flow("- swipe:\n    from:\n      id: signature-canvas\n    direction: RIGHT").mapNotNull { it.swipeCommand }.single()
        assertThat(directional.direction).isEqualTo(maestro.SwipeDirection.RIGHT)
        assertThat(directional.startRelative).isNull()
    }

    @Test
    fun `yaml - absolute points with from are refused`() {
        val e = assertThrows<Exception> { flow("- swipe:\n    from:\n      id: signature-canvas\n    start: \"30,500\"\n    end: \"340,500\"") }
        assertThat(generateSequence<Throwable>(e) { it.cause }.joinToString { it.message ?: "" }).contains("percentages of the element")
    }

    @Test
    fun `a malformed percentage is a clear message, not a NumberFormatException`() {
        for (bad in listOf("10.5%,50%", "x%,50%")) {
            val e = assertThrows<IllegalArgumentException> { ElementSwipe.parse(bad) }
            assertThat(e.message).contains("must be \"x%,y%\" with whole numbers")
        }
    }

    @Test
    fun `the point maths`() {
        val (a, b) = ElementSwipe.points(Bounds(10, 20, 101, 51), 1000, 1000, "0%,0%", "100%,100%", "x")
        assertThat(a).isEqualTo(Point(10, 20))
        assertThat(b).isEqualTo(Point(110, 70))
    }
}
