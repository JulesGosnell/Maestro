package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.DeviceInfo
import maestro.Driver
import maestro.Maestro
import maestro.Point
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.js.RhinoJsEngine
import maestro.orchestra.yaml.YamlCommandReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

/**
 * norn#491: `tapOn { …, unlessVisible: <terminal> }`. A target that is not found, or is lost before
 * the tap lands, passes ONLY on positive terminal evidence; otherwise it fails as before. Single-shot.
 * Acceptance (loki): unrelated warning + own record pending ⇒ the CALLER's own assertion is red; no
 * warning + missing target ⇒ red; loss before and during the tap; no replay or retry.
 */
class TapUnlessVisibleTest {

    private class Screens(val mock: Driver, val platform: Platform, val screens: List<TreeNode>) : Driver by mock {
        private var next = 0
        var taps = 0
        override fun deviceInfo() = DeviceInfo(platform, 390, 844, 390, 844)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode =
            screens[minOf(next++, screens.lastIndex)]
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        override fun tap(point: Point) { taps++ }
    }

    private fun screen(vararg ids: String) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][390,844]"),
        children = ids.mapIndexed { i, id ->
            TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[20,${100 + i * 100}][370,${160 + i * 100}]"))
        },
    )

    private fun run(driver: Screens, vararg commands: Command): Boolean {
        val orchestra = Orchestra(
            Maestro(driver),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, _ -> Orchestra.ErrorResolution.FAIL },
        )
        return runBlocking { orchestra.runFlow(commands.map { MaestroCommand(it) }) }
    }

    private val syncNow = ElementSelector(idRegex = "button-sync-now")
    private val warning = ElementSelector(idRegex = "sync-status-warning")
    private fun tap(unless: ElementSelector? = warning) = TapOnElementCommand(selector = syncNow, unlessVisible = unless)

    @Test
    fun `target present - taps once, exactly as without the option`() {
        val driver = Screens(mockk(relaxed = true), Platform.ANDROID, listOf(screen("button-sync-now")))
        assertThat(run(driver, tap())).isTrue()
        assertThat(driver.taps).isEqualTo(1)
    }

    @Test
    fun `target gone BEFORE the tap and terminal state visible - passes, nothing tapped`() {
        val driver = Screens(mockk(relaxed = true), Platform.ANDROID, listOf(screen("sync-status-warning")))
        assertThat(run(driver, tap())).isTrue()
        assertThat(driver.taps).isEqualTo(0)
    }

    @Test
    fun `target gone and NO terminal state - red, as today`() {
        val driver = Screens(mockk(relaxed = true), Platform.ANDROID, listOf(screen("something-else")))
        assertThat(run(driver, tap())).isFalse()
        assertThat(driver.taps).isEqualTo(0)
    }

    @Test
    fun `without the option a missing target is red, unchanged`() {
        val driver = Screens(mockk(relaxed = true), Platform.ANDROID, listOf(screen("sync-status-warning")))
        assertThat(run(driver, tap(unless = null))).isFalse()
    }

    @Test
    fun `an unrelated warning lets the tap pass, and the caller's own-record assertion is what goes red`() {
        // another record's warning is visible; our own kept-dose row never appears
        val driver = Screens(mockk(relaxed = true), Platform.ANDROID, listOf(screen("sync-status-warning")))
        val ownRecordKept = AssertConditionCommand(Condition(visible = ElementSelector(idRegex = "kept-dose-own")))
        assertThat(run(driver, tap(), ownRecordKept)).isFalse()
        assertThat(driver.taps).isEqualTo(0)
    }

    @Test
    fun `target lost DURING the tap (iOS stabilising read) and terminal visible - passes, single-shot`() {
        // read 1: lookup finds the button; then it vanishes while TapStableBounds re-reads, and the
        // terminal warning is what remains
        val withButton = screen("button-sync-now")
        val after = screen("sync-status-warning")
        val driver = Screens(mockk(relaxed = true), Platform.IOS, listOf(withButton, after))
        assertThat(run(driver, tap())).isTrue()
        assertThat(driver.taps).isEqualTo(0)
    }

    @Test
    fun `target lost DURING the tap and no terminal state - red`() {
        val driver = Screens(mockk(relaxed = true), Platform.IOS, listOf(screen("button-sync-now"), screen("other")))
        assertThat(run(driver, tap())).isFalse()
        assertThat(driver.taps).isEqualTo(0)
    }

    // ── YAML ────────────────────────────────────────────────────────────────

    private fun read(yaml: String): List<MaestroCommand> {
        val f = Files.createTempFile("flow", ".yaml")
        Files.writeString(f, "appId: com.example\n---\n$yaml\n")
        return YamlCommandReader.readCommands(f)
    }

    @Test
    fun `yaml - tapOn carries unlessVisible`() {
        val cmd = read("- tapOn:\n    id: button-sync-now\n    unlessVisible:\n      id: sync-status-warning")
            .mapNotNull { it.tapOnElement }.single()
        assertThat(cmd.selector.idRegex).isEqualTo("button-sync-now")
        assertThat(cmd.unlessVisible?.idRegex).isEqualTo("sync-status-warning")
        assertThat(cmd.description()).contains("unless")
    }

    @Test
    fun `yaml - unlessVisible is refused outside tapOn`() {
        val e = assertThrows<Exception> {
            read("- assertVisible:\n    id: x\n    unlessVisible:\n      id: y")
        }
        assertThat(generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("unlessVisible") == true }).isTrue()
    }

    @Test
    fun `yaml - unlessVisible on a bare point is refused`() {
        val e = assertThrows<Exception> {
            read("- tapOn:\n    point: 50%,50%\n    unlessVisible:\n      id: y")
        }
        assertThat(generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("unlessVisible") == true }).isTrue()
    }
}
