package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.DeviceInfo
import maestro.Driver
import maestro.Maestro
import maestro.MaestroException
import maestro.Point
import maestro.ScrollDirection
import maestro.SwipeDirection
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.js.RhinoJsEngine
import maestro.orchestra.yaml.YamlCommandReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

/**
 * norn#493: `scrollUntilVisible { progressBounded: true }`. No count, no clock: a swipe that changes
 * the container is progress; the first swipe that changes nothing fails, classified as a list end, a
 * stalled gesture/driver, or (no container) "no movement".
 */
class ProgressBoundedScrollTest {

    /** Each swipe advances to the next screen; the last screen repeats (the list stops moving). */
    /** [pressMs]: how long the device takes over the press that starts a swipe. */
    /** [lag]: reads after a swipe that still return the OLD screen (the movement lands late). */
    private class Pages(val mock: Driver, val platform: Platform, val screens: List<TreeNode>, val lag: Int = 0, val pressMs: Long = 0) : Driver by mock {
        var page = 0
        var swipes = 0
        private var pending = 0
        override fun deviceInfo() = DeviceInfo(platform, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
            if (pending > 0) { pending--; if (pending == 0) page = minOf(page + 1, screens.lastIndex); return screens[if (pending == 0) page else page] }
            return screens[page]
        }
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private fun advance() { swipes++; if (lag == 0) page = minOf(page + 1, screens.lastIndex) else pending = lag + 1 }
        override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
            // `input swipe`: moves are sent only while the clock allows; a slow press uses it up
            if (pressMs < durationMs) advance() else swipes++
        }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) = advance()
        override fun swipe(start: Point, end: Point, durationMs: Long) = advance()
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = advance()
        override fun swipe(swipeDirection: SwipeDirection, durationMs: Long) = advance()
    }

    /** A screen: a scrollable list [0,200][1080,1700] of rows, each 300 high, starting at [top]. */
    private fun list(top: Int, vararg ids: String, scrollable: Boolean = true) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
        children = listOf(
            TreeNode(
                attributes = mutableMapOf("bounds" to "[0,200][1080,1700]").apply { if (scrollable) put("scrollable", "true") },
                children = ids.mapIndexed { i, id ->
                    val y0 = (top + i * 300).coerceAtLeast(200)
                    val y1 = (top + i * 300 + 280).coerceAtMost(1700)
                    TreeNode(attributes = mutableMapOf("resource-id" to id, "text" to id, "bounds" to "[0,$y0][1080,$y1]"))
                }.filter { n -> n.attributes["bounds"]!!.let { b -> val ys = Regex("\\d+").findAll(b).map { it.value.toInt() }.toList(); ys[3] > ys[1] } },
            ),
        ),
    )

    private fun run(driver: Driver, command: Command, nudge: Boolean = false, sink: ((String) -> Unit)? = null): Pair<Boolean, Throwable?> =
        runAll(driver, listOf(command), sink, nudge)

    private fun runAll(driver: Driver, commands: List<Command>, sink: ((String) -> Unit)? = null, nudge: Boolean = false): Pair<Boolean, Throwable?> {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(driver),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        orchestra.progressLogSink = sink
        if (nudge) orchestra.edgeNudge = true // else the default (MAESTRO_NORN_EDGE_NUDGE unset: off)
        return runBlocking { orchestra.runFlow(commands.map { MaestroCommand(it) }) } to failure
    }

    private fun search(id: String, centre: Boolean = false, direction: ScrollDirection = ScrollDirection.DOWN) = ScrollUntilVisibleCommand(
        selector = ElementSelector(idRegex = id),
        direction = direction,
        visibilityPercentage = 100,
        centerElement = centre,
        progressBounded = true,
    )

    @Test
    fun `progress until the target appears - passes`() {
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(
            list(220, "a", "b", "c", "d", "e", "f"),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target"),
        ))
        val (ok, _) = run(driver, search("target"))
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    /** iOS-like: rows behind a tab bar that stays at [0,1750][1080,1900]; no scroll container. */
    private fun behindTabBar(vararg rows: Pair<String, Int>) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
        children = rows.map { (id, y) -> TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,$y][1080,${y + 200}]")) } +
            TreeNode(attributes = mutableMapOf("resource-id" to "tab-clients", "bounds" to "[0,1750][1080,1900]")),
    )

    @Test
    fun `norn#506 - a row on screen but under the tab bar is not visible yet, so the scroll goes on until it is clear`() {
        // artha run 47508196374: the row counted as 100% visible under the tab bar, and the tap hit tab-clients
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            behindTabBar("a" to 300, "b" to 600),
            behindTabBar("a" to 100, "b" to 400, "target" to 1640),
            behindTabBar("a" to -300, "b" to 0, "target" to 1200),
        ))
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(2)
    }

    @Test
    fun `norn#506 - at the list end, a row clipped by its own fixed container still passes, never a false red`() {
        fun page(top: Int) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = listOf(TreeNode(
                attributes = mutableMapOf("resource-id" to "list", "bounds" to "[0,200][1080,1700]"),
                children = listOf("a" to top, "target" to top + 1300).map { (id, y) ->
                    TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,$y][1080,${y + 200}]"))
                },
            )),
        )
        // the target ends at 1720, past the container's 1700 edge but on the screen; then nothing moves
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(page(1000), page(220)))
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
    }

    @Test
    fun `norn#506 - Android - the page BEHIND a sheet stays put while the sheet scrolls, and does not cover the sheet's field`() {
        // artha batch-1205a: mar-prn-reason / visit-notes-input in a sheet over the visit list. The list behind it was
        // learned as fixed and "covered" the field (17-87% clear), so the scroll ran to the sheet's end and went red.
        fun page(top: Int) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = listOf(
                TreeNode(attributes = mutableMapOf("resource-id" to "bg-1", "bounds" to "[0,700][1080,1000]")),
                TreeNode(attributes = mutableMapOf("resource-id" to "bg-2", "bounds" to "[0,1000][1080,1300]")),
                TreeNode(
                    attributes = mutableMapOf("resource-id" to "sheet", "bounds" to "[0,600][1080,1400]", "scrollable" to "true"),
                    children = listOf("a" to top, "b" to top + 300, "target" to top + 600)
                        .filter { (_, y) -> y + 200 > 600 && y < 1400 }
                        .map { (id, y) -> TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,${maxOf(y, 600)}][1080,${minOf(y + 200, 1400)}]")) },
                ),
            ),
        )
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(page(1000), page(600)))
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        // the nudge is off by default (norn#526 F3): the flush target is judged on its bounds, as before
        assertThat(driver.swipes).isEqualTo(1)
    }

    @org.junit.jupiter.api.Disabled("norn#508: RED-PENDING. Android covers are off (the page behind a sheet was learned as fixed); a bottom nav drawn AFTER the list is a real cover, and needs the draw-order rule")
    @Test
    fun `norn#508 - Android - a bottom nav drawn after the list covers a row, so the scroll goes on until it is clear`() {
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(
            behindTabBar("a" to 300, "b" to 600),
            behindTabBar("a" to 100, "b" to 400, "target" to 1640),
            behindTabBar("a" to -300, "b" to 0, "target" to 1200),
        ))
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(2)
    }

    @Test
    fun `a device too slow for a timed swipe still scrolls`() {
        // artha run 47221204412: the press took 1 s of a 601 ms swipe, so no move was ever sent
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(
            list(220, "a", "b", "c", "d", "e", "f"),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target"),
        ), pressMs = 60_000)
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    @Test
    fun `progress to the list end without the target - fails as end of list`() {
        // page 2: last row ends at 1500, strictly inside the 1700 viewport edge
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(
            list(220, "a", "b", "c", "d", "e", "f"),
            list(-380, "a", "b", "c", "d", "e", "f"),
        ))
        val (ok, e) = run(driver, search("absent"))
        assertThat(ok).isFalse()
        assertThat(e).isInstanceOf(MaestroException.ElementNotFound::class.java)
        assertThat(e!!.message).contains("Reached the end")
        assertThat(driver.swipes).isEqualTo(2)
    }

    @Test
    fun `a swipe that moves nothing mid-list - fails as a stalled gesture or driver`() {
        // rows run past the bottom edge, but the swipe changed nothing
        val stuck = list(220, "a", "b", "c", "d", "e", "f", "g")
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(stuck))
        val (ok, e) = run(driver, search("absent"))
        assertThat(ok).isFalse()
        assertThat(e!!.message).contains("stalled gesture or driver")
        assertThat(driver.swipes).isEqualTo(1)
    }

    @Test
    fun `no scrollable container (iOS) - fails as no movement`() {
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(list(220, "a", "b", "c", "d", "e", "f", "g", scrollable = false)))
        val (ok, e) = run(driver, search("absent"))
        assertThat(ok).isFalse()
        assertThat(e!!.message).contains("No movement")
    }

    /** A modal: the big page list behind it never moves; the modal's smaller list scrolls (norn#499). */
    private fun modal(top: Int, vararg ids: String) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
        children = listOf(
            TreeNode(
                attributes = mutableMapOf("bounds" to "[0,100][1080,1900]", "scrollable" to "true"),
                children = (0 until 6).map { i -> TreeNode(attributes = mutableMapOf("text" to "page$i", "bounds" to "[0,${100 + i * 300}][1080,${380 + i * 300}]")) },
            ),
            TreeNode(
                attributes = mutableMapOf("bounds" to "[100,600][980,1400]", "scrollable" to "true"),
                children = ids.mapIndexed { i, id -> top + i * 200 to id }
                    .filter { (y, _) -> y + 180 > 600 && y < 1400 }
                    .map { (y, id) -> TreeNode(attributes = mutableMapOf("resource-id" to id, "text" to id, "bounds" to "[100,${maxOf(y, 600)}][980,${minOf(y + 180, 1400)}]")) },
            ),
        ),
    )

    @Test
    fun `a modal list scrolls while the larger page behind it does not - progress, passes`() {
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(
            modal(620, "a", "b", "c", "d", "e", "target"),
            modal(-180, "a", "b", "c", "d", "e", "target"),
        ))
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
    }

    @Test
    fun `the movement lands after the first read - waited for as a condition, passes`() {
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            list(220, "a", "b", "c", "d", "e", "f", scrollable = false),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target", scrollable = false),
        ), lag = 2)
        val (ok, e) = run(driver, search("target"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    @Test
    fun `centring - target visible but not centrable and nothing moves (iOS, no container) - passes (norn#500)`() {
        // the target sits low on screen; the swipe moves nothing, so it can never reach the centre
        val screen = list(220, "a", "b", "c", "d", "target", scrollable = false)
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(screen))
        val (ok, e) = run(driver, search("target", centre = true))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    @Test
    fun `target already visible - passes without a swipe`() {
        val driver = Pages(mockk(relaxed = true), Platform.ANDROID, listOf(list(220, "a", "target")))
        val (ok, _) = run(driver, search("target"))
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(0)
    }

    // ── YAML ────────────────────────────────────────────────────────────────

    private fun read(yaml: String): List<MaestroCommand> {
        val f = Files.createTempFile("flow", ".yaml")
        Files.writeString(f, "appId: com.example\n---\n$yaml\n")
        return YamlCommandReader.readCommands(f)
    }

    @Test
    fun `yaml - progressBounded parses and has no timeout in its description`() {
        val cmd = read("- scrollUntilVisible:\n    element:\n      id: x\n    progressBounded: true")
            .mapNotNull { it.scrollUntilVisible }.single()
        assertThat(cmd.progressBounded).isTrue()
        assertThat(cmd.description()).contains("progress-bounded")
    }

    @Test
    fun `yaml - progressBounded with an explicit timeout is refused`() {
        val e = assertThrows<Exception> {
            read("- scrollUntilVisible:\n    element:\n      id: x\n    progressBounded: true\n    timeout: 30000")
        }
        assertThat(generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("progressBounded") == true }).isTrue()
    }

    @Test
    fun `yaml - without progressBounded the default timeout is unchanged`() {
        val cmd = read("- scrollUntilVisible:\n    element:\n      id: x")
            .mapNotNull { it.scrollUntilVisible }.single()
        assertThat(cmd.progressBounded).isFalse()
        assertThat(cmd.timeout).isEqualTo(ScrollUntilVisibleCommand.DEFAULT_TIMEOUT_IN_MILLIS)
    }

    @Test
    fun `norn#512 - the hook logs once before the first swipe and once per swipe, with the value the loop decided on`() {
        val lines = mutableListOf<String>()
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            behindTabBar("a" to 300, "b" to 600),
            behindTabBar("a" to 100, "b" to 400, "target" to 1640),
            behindTabBar("a" to -300, "b" to 0, "target" to 1200),
        ))
        val (ok, _) = run(driver, search("target")) { lines += it }
        assertThat(ok).isTrue()
        assertThat(lines.filter { it.startsWith("Progress (norn#493) before first swipe UP: container=none") }).hasSize(1)
        assertThat(lines.filter { it.startsWith("Progress (norn#493) swipe ") }).hasSize(2)
        // swipe 2 started from the target under the tab bar: on screen 100%, clear of the tab bar 55%; the loop used 55%
        assertThat(lines.last()).contains("decided(pre-swipe)=55% (raw=100%, fixed-clear=55%)")
    }

    /** iOS-like sheet that does not scroll: a sibling row with the target drawn over it, and a status label. */
    private fun sheet(target: Boolean, battery: Int) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
        children = listOfNotNull(
            TreeNode(attributes = mutableMapOf("text" to "Not charging", "bounds" to "[800,10][${800 + battery},60]")),
            TreeNode(attributes = mutableMapOf("resource-id" to "med-item-prn", "bounds" to "[16,441][359,536]")),
            if (target) TreeNode(attributes = mutableMapOf("resource-id" to "mar-prn-reason", "bounds" to "[49,438][326,516]")) else null,
        ),
    )

    @Test
    fun `norn#517 - a screen that does not scroll learns no covers, so a fully visible target over a sibling row passes`() {
        // artha 48055469336: nothing scrolled, only a label resized; the sibling row was learned as fixed and the
        // 100%-on-screen target scored 4%, then failed as "No movement"
        val lines = mutableListOf<String>()
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(sheet(false, 200), sheet(true, 240)))
        val (ok, e) = run(driver, search("mar-prn-reason")) { lines += it }
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
        assertThat(lines.filter { it.contains("norn#517") }).hasSize(1)
    }

    /**
     * norn#515: a list whose content moves [fling] x the finger's travel (a swipe carries momentum). Rows are
     * clipped to the container [0,200][1080,1700], as Android reports them.
     */
    private class Flinging(val mock: Driver, val fling: Int, var target: Int, val toast: Boolean = false) : Driver by mock {
        var swipes = 0
        val travels = mutableListOf<Int>()
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private fun move(dy: Int) { swipes++; travels += dy; if (target > -500) target += dy * fling } // the list ends
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) =
            move(if (direction == SwipeDirection.UP) (1920 * 0.1).toInt() - elementPoint.y else (1920 * 0.9).toInt() - elementPoint.y)
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = move(end.y - start.y)
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = (if (toast && swipes > 0) listOf(TreeNode(attributes = mutableMapOf("resource-id" to "toast", "bounds" to "[100,1750][980,1850]"),
                children = listOf(TreeNode(attributes = mutableMapOf("text" to "Saved", "bounds" to "[120,1760][960,1840]"))))) else emptyList()) + listOf(TreeNode(
                attributes = mutableMapOf("bounds" to "[0,200][1080,1700]", "scrollable" to "true", "resource-id" to "list"),
                children = listOf(
                    TreeNode(attributes = mutableMapOf("resource-id" to "row-$target", "bounds" to "[0,${maxOf(200, target - 900)}][1080,${minOf(1700, maxOf(200, target - 700))}]")),
                ) + (if (target + 200 > 200 && target < 1700)
                    listOf(TreeNode(attributes = mutableMapOf("resource-id" to "target", "bounds" to "[48,${maxOf(200, target)}][1032,${minOf(1700, target + 200)}]")))
                else emptyList()),
            )),
        )
    }

    @Test
    fun `norn#515 - a visible off-centre target is centred by one swipe of only its offset, and never lost`() {
        // artha 47982282601: the full fixed swipe threw a fully visible card past the top of the list
        val driver = Flinging(mockk(relaxed = true), fling = 2, target = 1500)
        val (ok, e) = run(driver, search("target", centre = true))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
        // target centre 1600, the list's centre 950: 650 to travel, capped at 40% of the 1500 px list = 600 (not the full 768)
        assertThat(driver.travels).containsExactly(-600)
    }

    @Test
    fun `norn#515 - a target seen and then lost after a swipe is not decided there - the later failure carries the sighting`() {
        val driver = Flinging(mockk(relaxed = true), fling = 4, target = 1500)
        val (ok, e) = run(driver, search("target", centre = true))
        assertThat(ok).isFalse()
        assertThat(e).isInstanceOf(MaestroException.ElementNotFound::class.java)
        assertThat(e!!.message).doesNotContain("Overshoot")
        // before: root, list, row, target; after: root, list, row (the target is gone). The search went on to swipe 2.
        assertThat(e.message).contains("was seen at Bounds(x=48, y=1500, width=984, height=200) before swipe 1, lost after it (hierarchy nodes 4 → 3)")
        assertThat(driver.swipes).isEqualTo(2)
    }

    /**
     * norn#526: Android clips node bounds to the scroll container. A pane [0,446][1080,1596] holds a card 381 high
     * whose top is at [cardTop]; the card is reported clipped to the pane. A swipe moves the content by the finger's travel.
     */
    private class ClippedPane(val mock: Driver, var cardTop: Int, val stopAt: Int = Int.MAX_VALUE, val paneTop: Int = 446, val paneBottom: Int = 1596, val minTop: Int = Int.MIN_VALUE, val factor: Int = 1) : Driver by mock {
        var swipes = 0
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private fun move(dy: Int) { swipes++; cardTop = (cardTop + dy * factor).coerceIn(minTop, stopAt) }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) =
            move(if (direction == SwipeDirection.UP) (1920 * 0.1).toInt() - elementPoint.y else (1920 * 0.9).toInt() - elementPoint.y)
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = move(end.y - start.y)
        val wholeOnScreen get() = cardTop >= paneTop && cardTop + 381 <= paneBottom
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = listOf(TreeNode(
                attributes = mutableMapOf("bounds" to "[0,$paneTop][1080,$paneBottom]", "scrollable" to "true"),
                children = listOf(
                    TreeNode(attributes = mutableMapOf("resource-id" to "header", "bounds" to "[0,${maxOf(paneTop, cardTop + 400)}][1080,${minOf(paneBottom, cardTop + 500)}]")),
                    TreeNode(attributes = mutableMapOf("resource-id" to "card", "bounds" to "[48,${maxOf(paneTop, cardTop)}][1032,${minOf(paneBottom, cardTop + 381)}]")),
                ),
            )),
        )
    }

    @Test
    fun `norn#526 - Android - a card clipped to the pane's leading edge is nudged in before it counts as visible`() {
        // artha 48761752505: card [48,446][1032,528] in pane [0,446][1080,1596]; the UP search passed on an 82 px tail
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 528 - 381)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
        assertThat(driver.wholeOnScreen).isTrue()
    }

    @Test
    fun `norn#526 - Android - a card flush with the pane edge at the list end is whole, and passes after one nudge`() {
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 446, stopAt = 446)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    private fun orchestra() = Orchestra(Maestro(Pages(mockk(relaxed = true), Platform.ANDROID, listOf(list(220, "a")))))
    private fun element(y0: Int, y1: Int) = maestro.UiElement(TreeNode(), maestro.Bounds(48, y0, 984, y1 - y0))

    @Test
    fun `norn#515 review - a target past the centre gets a reverse swipe of its signed offset`() {
        // scrolling DOWN swipes UP; the target's centre 600 is ABOVE the screen centre 960: the finger goes DOWN 360
        val (start, end) = orchestra().centringSwipe(element(500, 700), SwipeDirection.UP, 1080, 1920)!!
        assertThat(start).isEqualTo(Point(540, 960))
        assertThat(end).isEqualTo(Point(540, 1320))
    }

    @Test
    fun `norn#515 review - a centring offset below 5% of the axis sends no swipe (it would land as a tap)`() {
        assertThat(orchestra().centringSwipe(element(900, 1000), SwipeDirection.UP, 1080, 1920)).isNull()
        // end to end: a card flush with a pane edge 10 px from the centre is not nudged
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 1000 - 381, paneTop = 900, paneBottom = 1700)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(0)
    }

    @Test
    fun `norn#526 review - Android - a card clipped at the TRAILING edge gets one reverse nudge and is whole`() {
        // UP search: content comes in at the top; this card's top 82 px show at the pane's bottom edge
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 1596 - 82)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
        assertThat(driver.wholeOnScreen).isTrue()
    }

    @Test
    fun `norn#526 review - Android - a whole card flush with the trailing edge at the list end passes after one nudge`() {
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 1596 - 381, minTop = 1596 - 381)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(1)
    }

    /**
     * artha 48810766498: an infinite list. Rows 100 high in a pane [0,446][1080,1596] and a 50-high footer after
     * them. Any swipe while the footer shows pages in 11 more rows, each with a label child, and the footer moves
     * on past them. Bounds clipped to the pane, as Android reports them.
     */
    private class Paginating(val mock: Driver, val recycler: Boolean = false) : Driver by mock {
        var swipes = 0
        var pages = 1
        var contentTop = 446
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private val footerTop get() = contentTop + pages * 1100
        private fun move(dy: Int) {
            swipes++
            val footerShowing = footerTop < 1596 && footerTop + 50 > 446
            contentTop += dy
            if (footerShowing && pages < 3) pages++
        }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) =
            move(if (direction == SwipeDirection.UP) (1920 * 0.1).toInt() - elementPoint.y else (1920 * 0.9).toInt() - elementPoint.y)
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = move(end.y - start.y)
        private fun clip(id: String, y: Int, h: Int, children: List<TreeNode> = emptyList()) =
            if (y + h <= 446 || y >= 1596) null
            else TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[48,${maxOf(446, y)}][1032,${minOf(1596, y + h)}]"), children = children)
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = listOf(TreeNode(
                attributes = mutableMapOf("bounds" to "[0,446][1080,1596]", "scrollable" to "true"),
                children = (0 until pages * 11).mapNotNull { i ->
                    val y = contentTop + i * 100
                    if (recycler) clip("row", y, 100, listOfNotNull(clip("", y, 40)?.also { it.attributes["text"] = "Notification $i" }))
                    else clip("row-$i", y, 100, if (i >= 11) listOfNotNull(clip("label-$i", y, 40)) else emptyList())
                } + listOfNotNull(clip("notification-list-end", footerTop, 50)),
            )),
        )
    }

    @Test
    fun `artha 48810766498 - a flush footer that pages in more content when nudged is found again, not an overshoot`() {
        val driver = Paginating(mockk(relaxed = true))
        val (ok, e) = run(driver, search("notification-list-end"), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.pages).isEqualTo(2) // the nudge paged in page 2; its footer is found whole
    }

    @Test
    fun `smithr - RecyclerView rows share one resource-id and differ only in a child's text - paging still passes`() {
        val driver = Paginating(mockk(relaxed = true), recycler = true)
        val (ok, e) = run(driver, search("notification-list-end"), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.pages).isEqualTo(2)
    }


    /** iOS-like: no scroll container; rows and a target straight under the root. */
    private fun flat(vararg rows: Pair<String, Int>) = TreeNode(
        attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
        children = rows.map { (id, y) -> TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,$y][1080,${y + 100}]")) },
    )

    @Test
    fun `T1 artha 48819772447 - iOS - a footer swapped for a loading spinner, then paged on, is found again`() {
        // the footer is half off the bottom (seen, not yet 100%); a swipe swaps it for loading-more; the next page brings it back
        val driver = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            flat("a" to 1000, "b" to 1400, "notification-list-end" to 1870),
            flat("b" to 600, "notification-list-loading-more" to 1070),
            flat("b" to 200, "c" to 600, "d" to 1000, "notification-list-end" to 1400),
        ))
        val (ok, e) = run(driver, search("notification-list-end"))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(2)
    }

    @Test
    fun `T4 norn#526 F3 - the edge nudge is off by default - a flush target is judged on its bounds, no swipe (as 241c5965)`() {
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 528 - 381)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.swipes).isEqualTo(0)
    }

    /**
     * artha 48819772447 family/mar: a pane [0,699][1080,1596] (centre 1147; the screen's is 960) holds a card 779
     * high whose name row is its top 65 px, with rows above and below. Bounds are clipped to the pane.
     */
    private class MarPane(val mock: Driver, var cardTop: Int) : Driver by mock {
        var swipes = 0
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 1080, 1920, 1080, 1920)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        private fun move(dy: Int) { swipes++; cardTop += dy }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) =
            move(if (direction == SwipeDirection.UP) (1920 * 0.1).toInt() - elementPoint.y else (1920 * 0.9).toInt() - elementPoint.y)
        override fun swipeWithFixedMoves(start: Point, end: Point, durationMs: Long) = move(end.y - start.y)
        private fun clip(id: String, y: Int, h: Int, text: String? = null, children: List<TreeNode> = emptyList()) =
            if (y + h <= 699 || y >= 1596) null
            else TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[48,${maxOf(699, y)}][1032,${minOf(1596, y + h)}]")
                .apply { if (text != null) put("text", text) }, children = children)
        val nameInside get() = cardTop + 10 >= 699 && cardTop + 75 <= 1596
        override fun contentDescriptor(excludeKeyboardElements: Boolean) = TreeNode(
            attributes = mutableMapOf("bounds" to "[0,0][1080,1920]"),
            children = listOf(TreeNode(
                attributes = mutableMapOf("bounds" to "[0,699][1080,1596]", "scrollable" to "true"),
                children = listOfNotNull(
                    clip("row-above", cardTop - 400, 380),
                    clip("med-1", cardTop, 779, children = listOfNotNull(clip("med-1-name", cardTop + 10, 65, text = "Paracetamol"))),
                    clip("row-below", cardTop + 799, 380),
                ),
            )),
        )
    }

    @Test
    fun `T2 artha 48819772447 - Android - nudging a tall card leaves its top row in the pane, so the next search finds it`() {
        val driver = MarPane(mockk(relaxed = true), cardTop = 960)
        val (ok, e) = runAll(driver, listOf(search("med-1"), search("med-1-name")), nudge = true)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.nameInside).isTrue()
    }

    @Test
    fun `T3 norn#526 F2 - a trailing-flush target gets a REVERSE nudge even with its clipped centre past the screen centre`() {
        // search DOWN swipes UP; pane [0,699][1080,1596]; the target is cut at the pane's top: [699,1300], centre 999 > 960
        val container = maestro.Bounds(0, 699, 1080, 897)
        val (start, end) = orchestra().nudgeSwipe(element(699, 1300), SwipeDirection.UP, leading = false, 1080, 1920, container)!!
        assertThat(start).isEqualTo(Point(540, 1147))
        assertThat(end.y - start.y).isEqualTo(1147 - 999) // DOWN: content back towards the pane's top edge
    }

    @Test
    fun `norn#526 (B) - a nudge that makes the target worse stops nudging, and the failure says so`() {
        // the content moves AGAINST the finger: the forward nudge throws the 82 px tail out of the pane
        val driver = ClippedPane(mockk(relaxed = true), cardTop = 528 - 381, minTop = -400, factor = -1)
        val (ok, e) = run(driver, search("card", direction = ScrollDirection.UP), nudge = true)
        assertThat(ok).isFalse()
        assertThat(e!!.message).contains("the edge nudge made id: card worse (Bounds(x=48, y=446, width=984, height=82) -> gone), nudging stopped (norn#526)")
    }

    @Test
    fun `smithr - in a 500 px container on a 2400 px screen the nudge and the centring swipe are capped at 40% of the container`() {
        // container [0,1000][1080,1500], centre 1250; a target clipped to its bottom edge [1450,1500], centre 1475
        val container = maestro.Bounds(0, 1000, 1080, 500)
        for ((start, end) in listOf(
            orchestra().nudgeSwipe(element(1450, 1500), SwipeDirection.UP, leading = true, 1080, 2400, container)!!,
            orchestra().centringSwipe(element(1450, 1500), SwipeDirection.UP, 1080, 2400, container)!!,
        )) {
            assertThat(start).isEqualTo(Point(540, 1250))
            assertThat(end.y - start.y).isEqualTo(-200) // 40% of 500, not min(225, 40% of 2400)
            assertThat(end.y).isIn(com.google.common.collect.Range.closed(1000, 1500)) // the finger stays on the list
        }
    }
}
