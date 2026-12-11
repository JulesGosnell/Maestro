package maestro.orchestra

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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
 * artha 48819772447: the two reds, replayed from the RECORDED hierarchies of that run
 * (src/test/resources/recorded-48819772447; text other than "Paracetamol" replaced by placeholders, uuids masked).
 * Each test says which reads are recorded verbatim and which are derived from them, and from what evidence.
 * Self-contained, so the same file runs against 1c310223 (red) and the fix (green).
 */
class RecordedScrollTest {

    private fun load(name: String): TreeNode {
        fun node(j: JsonNode): TreeNode = TreeNode(
            attributes = j["attributes"].fields().asSequence().associate { it.key to it.value.asText() }.toMutableMap(),
            children = j["children"].map { node(it) },
        )
        return node(ObjectMapper().readTree(javaClass.getResource("/recorded-48819772447/$name")))
    }

    /** A copy of [root] with every node's bounds and subtree rewritten by [f]; f returns null to drop a node. */
    private fun rewrite(root: TreeNode, f: (TreeNode, List<TreeNode>) -> TreeNode?): TreeNode? {
        val kids = root.children.mapNotNull { rewrite(it, f) }
        return f(root, kids)
    }

    private fun bounds(n: TreeNode): IntArray = Regex("-?\\d+").findAll(n.attributes["bounds"] ?: "[0,0][0,0]").map { it.value.toInt() }.toList().toIntArray()

    private fun run(driver: Driver, commands: List<Command>, nudge: Boolean): Pair<Boolean, Throwable?> {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(driver),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        // the norn#526 opt-in where it exists (1c310223 has none: it always nudged on Android)
        if (nudge) Orchestra::class.java.methods.firstOrNull { it.name.startsWith("setEdgeNudge") }?.invoke(orchestra, true)
        return runBlocking { orchestra.runFlow(commands.map { MaestroCommand(it) }) } to failure
    }

    private fun search(id: String, text: String? = null) = ScrollUntilVisibleCommand(
        selector = ElementSelector(idRegex = id, textRegex = text),
        direction = ScrollDirection.DOWN,
        visibilityPercentage = 100,
        centerElement = false,
        progressBounded = true,
    )

    /** Sequential reads: each swipe shows the next; the last repeats. */
    private class Reads(val mock: Driver, val platform: Platform, val w: Int, val h: Int, val reads: List<TreeNode>) : Driver by mock {
        var swipes = 0
        override fun deviceInfo() = DeviceInfo(platform, w, h, w, h)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = reads[minOf(swipes, reads.lastIndex)]
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) { swipes++ }
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) { swipes++ }
    }

    @Test
    fun `T1 recorded - iOS - the footer swapped for loading-more is not an overshoot, the search goes on and finds it`() {
        // RECORDED: the read at the command's start (top of the list) and the read after swipe 7 (footer gone,
        // notification-list-loading-more [16,702][359,762] in its place).
        // DERIVED: the read before swipe 7 = the loading-more read with the spinner node replaced by the footer at its
        // logged bounds [16,687] h=56 (maestro.log: "seen at Bounds(x=16, y=687, width=343, height=56)"); and the next
        // page = the same read with the footer at [16,560][359,616], clear of the tab bar (y=727).
        val start = load("ios-visit-notifications-initial.json")
        val loading = load("ios-visit-notifications-loading-more.json")
        fun footerAt(y0: Int, y1: Int) = rewrite(loading) { n, kids ->
            if (n.attributes["resource-id"] == "notification-list-loading-more")
                TreeNode(attributes = mutableMapOf("resource-id" to "notification-list-end", "bounds" to "[16,$y0][359,$y1]"), children = kids)
            else TreeNode(attributes = n.attributes, children = kids)
        }!!
        val driver = Reads(mockk(relaxed = true), Platform.IOS, 375, 812, listOf(start, footerAt(687, 743), loading, footerAt(560, 616)))
        val (ok, e) = run(driver, listOf(search("notification-list-end")), nudge = false)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(3)
    }

    /**
     * The family/mar pane, replayed by offset. RECORDED: the read at the start of the Paracetamol search (pane
     * family-mar-view [0,699][1080,1596]; family-mar-medication-1 clipped to [48,699][1032,1346]). DERIVED from the
     * run's Progress lines: the card's true bounds [48,567][1032,1346] (779 high: [960,1596] clipped before the first
     * nudge, [699,1421] after 318 up) and its name row family-mar-medication-1-name "Paracetamol" 45..110 px below
     * the card's top (logged at [93,1005][367,1070] with the card at 960). Content in the pane moves with the finger
     * and is clipped to the pane, as Android reports it.
     */
    private inner class MarReplay(val mock: Driver, var offset: Int) : Driver by mock {
        var swipes = 0
        private val base: TreeNode = rewrite(load("android-family-mar-paracetamol-search-start.json")) { n, kids ->
            val id = n.attributes["resource-id"]
            val attrs = n.attributes.toMutableMap()
            if (id == "family-mar-medication-1") attrs["bounds"] = "[48,567][1032,1346]"
            val name = TreeNode(attributes = mutableMapOf("resource-id" to "family-mar-medication-1-name", "text" to "Paracetamol", "bounds" to "[93,612][367,677]"))
            val withName = if (kids.any { it.attributes["resource-id"] == "family-mar-medication-1" }) kids.flatMap {
                if (it.attributes["resource-id"] == "family-mar-medication-1") listOf(it, name) else listOf(it)
            } else kids
            TreeNode(attributes = attrs, children = withName)
        }!!
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private fun move(dy: Int) { swipes++; offset += dy }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) =
            move(if (direction == SwipeDirection.UP) (1920 * 0.1).toInt() - elementPoint.y else (1920 * 0.9).toInt() - elementPoint.y)
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = move(end.y - start.y)
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
            fun shift(n: TreeNode): TreeNode? {
                val b = bounds(n)
                val y0 = b[1] + offset
                val y1 = b[3] + offset
                if (y1 <= 699 || y0 >= 1596) return null
                return TreeNode(attributes = n.attributes.toMutableMap().apply { put("bounds", "[${b[0]},${maxOf(699, y0)}][${b[2]},${minOf(1596, y1)}]") },
                    children = n.children.mapNotNull { shift(it) })
            }
            return rewrite(base) { n, kids ->
                if (n.attributes["resource-id"] == "family-mar-view") TreeNode(attributes = n.attributes, children = n.children.mapNotNull { shift(it) })
                else TreeNode(attributes = n.attributes, children = kids)
            }!!
        }
        val nameTop get() = 612 + offset
    }

    @Test
    fun `T2 recorded - Android - nudging the 779 px card keeps its Paracetamol row in the pane, so the next search finds it`() {
        // replay from where command A started: the card at [960,1596] clipped (true top 960 = 567 + 393)
        val driver = MarReplay(mockk(relaxed = true), offset = 393)
        val (ok, e) = run(driver, listOf(search("family-mar-medication-1"), search("family-mar-medication-1-name", "Paracetamol")), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.nameTop).isAtLeast(699)
    }
}
