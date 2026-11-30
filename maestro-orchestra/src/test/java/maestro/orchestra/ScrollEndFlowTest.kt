package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.DeviceInfo
import maestro.Driver
import maestro.Maestro
import maestro.Point
import maestro.ScrollDirection
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.js.RhinoJsEngine
import org.junit.jupiter.api.Test

/**
 * norn#492 regressions at the Orchestra level: centring at a list end, and the visibility threshold.
 */
class ScrollEndFlowTest {

    // A static screen (the list cannot move) on a 1080x1920 Android-like device.
    private class Still(val mock: Driver, val screen: TreeNode) : Driver by mock {
        var swipes = 0
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode = screen
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) { swipes++ }
    }

    private fun node(bounds: String, id: String? = null, scrollable: Boolean = false, vararg children: TreeNode) = TreeNode(
        attributes = mutableMapOf("bounds" to bounds).apply {
            if (id != null) put("resource-id", id)
            if (scrollable) put("scrollable", "true")
        },
        children = children.toList(),
    )

    private fun run(driver: Still, command: Command): Boolean {
        val orchestra = Orchestra(
            Maestro(driver),
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, _ -> Orchestra.ErrorResolution.FAIL },
        )
        return runBlocking { orchestra.runFlow(listOf(MaestroCommand(command))) }
    }

    private fun scrollTo(id: String, centre: Boolean, percent: Int = 60) = ScrollUntilVisibleCommand(
        selector = ElementSelector(idRegex = id),
        direction = ScrollDirection.DOWN,
        visibilityPercentage = percent,
        timeout = "60000",
        centerElement = centre,
    )

    @Test
    fun `centring ends after ONE no-change swipe when the target is fully visible at the list end`() {
        // artha run 46313301785: Sign Out centre 1346, the centre band ends at 1344, list at its end
        val screen = node(
            "[0,0][1080,1920]", null, false,
            node("[0,264][1080,1598]", null, true,
                node("[48,300][1032,1200]", "account-card"),
                node("[48,1266][1032,1427]", "button-sign-out"),
            ),
        )
        val driver = Still(mockk(relaxed = true), screen)

        assertThat(run(driver, scrollTo("button-sign-out", centre = true))).isTrue()
        // before the fix: 5 swipes, then a count-based fallback that raced the time bound
        assertThat(driver.swipes).isEqualTo(1)
    }

    @Test
    fun `visibilityPercentage keeps its fraction - 60 means 60, not 0`() {
        assertThat(scrollTo("x", centre = false, percent = 60).visibilityPercentageNormalized).isEqualTo(0.6)
        assertThat(scrollTo("x", centre = false, percent = 100).visibilityPercentageNormalized).isEqualTo(1.0)
        assertThat(scrollTo("x", centre = false, percent = 1).visibilityPercentageNormalized).isEqualTo(0.01)
    }
}
