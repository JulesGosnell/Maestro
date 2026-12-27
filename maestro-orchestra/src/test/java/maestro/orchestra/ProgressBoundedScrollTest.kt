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
import maestro.utils.network.XCUITestServerError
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

    private fun run(driver: Driver, command: Command): Pair<Boolean, Throwable?> {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(driver),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        return runBlocking { orchestra.runFlow(listOf(MaestroCommand(command))) } to failure
    }

    private fun search(id: String, centre: Boolean = false) = ScrollUntilVisibleCommand(
        selector = ElementSelector(idRegex = id),
        direction = ScrollDirection.DOWN,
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

    // ── A read the driver could not answer (artha main 52020880939) ─────────

    /** The runner's 500, verbatim: the keyboard's process went away while its status bars were read. */
    private fun miss() = XCUITestServerError.TransientIssue(
        "viewHierarchy",
        """{"code":"internal","errorMessage":"XCTest recorded an issue during /viewHierarchy: Failed to resolve query: (Underlying Error: Error kAXErrorInvalidUIElement getting snapshot)"}""",
    )

    /**
     * An iPhone list whose target is on screen but not centred, so the lookup is exactly ONE read (read 1),
     * read 2 is the one before the swipe and read 3 the first one after it. The swipe centres the target.
     * [missing] decides, per read, whether the driver answers; [settleMisses]: settle waits that end on a miss.
     * [missesBeforeGesture]: swipes whose own settle wait, BEFORE the finger moves, ends on a miss (IOSDriver.swipe).
     */
    private inner class Flaky(
        val pages: Pages,
        var settleMisses: Int = 0,
        var missesBeforeGesture: Int = 0,
        val settleMissMs: Long = 0,
        val missing: Flaky.() -> Boolean = { false },
    ) : Driver by pages {
        var reads = 0
        var readsAfterSwipe = 0
        var misses = 0
        var settles = 0
        private var firstMissAt = 0L
        fun missingForMs() = if (firstMissAt == 0L) 0L else (System.nanoTime() - firstMissAt) / 1_000_000
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
            reads++
            if (pages.swipes > 0) readsAfterSwipe++
            if (missing()) {
                if (firstMissAt == 0L) firstMissAt = System.nanoTime()
                misses++
                throw miss()
            }
            return pages.contentDescriptor(excludeKeyboardElements)
        }
        override fun swipeWithFixedMoves(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
            if (missesBeforeGesture > 0) { missesBeforeGesture--; Thread.sleep(settleMissMs); throw miss() }
            pages.swipeWithFixedMoves(elementPoint, direction, durationMs)
        }
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
            settles++
            if (settleMisses > 0) { settleMisses--; Thread.sleep(settleMissMs); throw miss() }
            return null
        }
    }

    private fun lowThenCentred(lag: Int = 0) = Pages(mockk(relaxed = true), Platform.IOS, listOf(
        list(220, "a", "b", "c", "d", "target", scrollable = false),
        list(-380, "a", "b", "c", "d", "target", "e", "f", scrollable = false),
    ), lag = lag)

    private fun centre(settleMs: Int?) = search("target", centre = true).copy(waitToSettleTimeoutMs = settleMs)

    @Test
    fun `one miss on the read before the first swipe - read again, passes (artha 52020880939)`() {
        val driver = Flaky(lowThenCentred()) { reads == 2 }
        val (ok, e) = run(driver, centre(1000))
        assertThat(driver.misses).isEqualTo(1)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.pages.swipes).isEqualTo(1)
    }

    @Test
    fun `several misses in a row before the swipe - passes, also with no settle bound given`() {
        for (settleMs in listOf(1000, null)) {
            val driver = Flaky(lowThenCentred()) { reads in 2..5 }
            val (ok, e) = run(driver, centre(settleMs))
            assertThat(driver.misses).isEqualTo(4)
            assertThat(e).isNull()
            assertThat(ok).isTrue()
            assertThat(driver.pages.swipes).isEqualTo(1)
        }
    }

    @Test
    fun `reads that keep missing past the limit - fail with the same error, and nothing is swiped`() {
        val driver = Flaky(lowThenCentred()) { reads >= 2 }
        val (ok, e) = run(driver, centre(300))
        assertThat(ok).isFalse()
        assertThat(e).isEqualTo(miss())
        assertThat(driver.misses).isAtLeast(2)
        assertThat(driver.missingForMs()).isAtLeast(250)
        assertThat(driver.pages.swipes).isEqualTo(0)
    }

    @Test
    fun `a bound of 0 still gives one more read, and only one`() {
        val once = Flaky(lowThenCentred()) { reads == 2 }
        assertThat(run(once, centre(0)).first).isTrue()

        val twice = Flaky(lowThenCentred()) { reads in 2..3 }
        val (ok, e) = run(twice, centre(0))
        assertThat(ok).isFalse()
        assertThat(e).isEqualTo(miss())
        assertThat(twice.misses).isEqualTo(2)
    }

    @Test
    fun `misses after the swipe - read again, never swiped again`() {
        val driver = Flaky(lowThenCentred()) { readsAfterSwipe in 1..3 }
        val (ok, e) = run(driver, centre(1000))
        assertThat(driver.misses).isEqualTo(3)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.pages.swipes).isEqualTo(1)
    }

    @Test
    fun `misses use up none of the time the movement has to show - not taken for a list that stopped`() {
        // 700 ms of misses, then five reads of the old screen (about 500 ms), then the movement
        // the target is absent before the swipe: "nothing moved" would be a failure here
        val pages = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            list(220, "a", "b", "c", "d", "e", "f", scrollable = false),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target", scrollable = false),
        ), lag = 5)
        val driver = Flaky(pages) { pages.swipes > 0 && missingForMs() < 700 }
        val (ok, e) = run(driver, search("target").copy(waitToSettleTimeoutMs = 1000))
        assertThat(driver.misses).isAtLeast(2)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(pages.swipes).isEqualTo(1)
    }

    @Test
    fun `one read that hangs past the bound and then misses - its own time is not the screen's either`() {
        // found by smithr: 1.3 s inside ONE missed read, a 1 s bound, then three reads of the old screen
        val pages = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            list(220, "a", "b", "c", "d", "e", "f", scrollable = false),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target", scrollable = false),
        ), lag = 3)
        val driver = Flaky(pages) { (readsAfterSwipe == 1).also { if (it) Thread.sleep(1300) } }
        val (ok, e) = run(driver, search("target").copy(waitToSettleTimeoutMs = 1000))
        assertThat(driver.misses).isEqualTo(1)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(pages.swipes).isEqualTo(1)
    }

    @Test
    fun `a settle wait that ends on a miss - settles again, never swiped again`() {
        val driver = Flaky(lowThenCentred(), settleMisses = 2)
        val (ok, e) = run(driver, centre(1000))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.settles).isEqualTo(3)
        assertThat(driver.pages.swipes).isEqualTo(1)
    }

    @Test
    fun `a miss in the settle wait BEFORE the finger moves - the swipe is still made, exactly once`() {
        // the target is absent before the swipe: a swipe that was lost would end as "No movement"
        val pages = Pages(mockk(relaxed = true), Platform.IOS, listOf(
            list(220, "a", "b", "c", "d", "e", "f", scrollable = false),
            list(-1100, "a", "b", "c", "d", "e", "f", "g", "h", "target", scrollable = false),
        ))
        val driver = Flaky(pages, settleMisses = 1, missesBeforeGesture = 2)
        val (ok, e) = run(driver, search("target").copy(waitToSettleTimeoutMs = 1000))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(pages.swipes).isEqualTo(1)
        assertThat(driver.settles).isEqualTo(2)
    }

    @Test
    fun `one slow miss before the gesture and one after it - each wait has its own limit, passes`() {
        // together 1.2 s with a 1 s bound; neither wait outlasts it by itself
        val driver = Flaky(lowThenCentred(), settleMisses = 1, missesBeforeGesture = 1, settleMissMs = 600)
        val (ok, e) = run(driver, centre(1000))
        assertThat(e).isNull()
        assertThat(ok).isTrue()
        assertThat(driver.pages.swipes).isEqualTo(1)
        assertThat(driver.settles).isEqualTo(2)
    }

    @Test
    fun `misses before the finger moves that outlast the limit - fail with the same error, nothing swiped`() {
        val driver = Flaky(lowThenCentred(), missesBeforeGesture = Int.MAX_VALUE)
        val (ok, e) = run(driver, centre(300))
        assertThat(ok).isFalse()
        assertThat(e).isEqualTo(miss())
        assertThat(driver.pages.swipes).isEqualTo(0)
    }

    @Test
    fun `a lookup that ends on a miss - looked up again, passes`() {
        // the lookup polls for 500 ms by itself; the misses outlast it
        val driver = Flaky(lowThenCentred()) { missingForMs() < 700 }
        val (ok, e) = run(driver, centre(1500))
        assertThat(driver.misses).isAtLeast(2)
        assertThat(e).isNull()
        assertThat(ok).isTrue()
    }

    @Test
    fun `any other driver error is still fatal at once`() {
        val pages = lowThenCentred()
        var reads = 0
        val driver = object : Driver by pages {
            override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
                if (++reads == 2) throw XCUITestServerError.UnknownFailure("boom")
                return pages.contentDescriptor(excludeKeyboardElements)
            }
        }
        val (ok, e) = run(driver, centre(1000))
        assertThat(ok).isFalse()
        assertThat(e).isEqualTo(XCUITestServerError.UnknownFailure("boom"))
        assertThat(pages.swipes).isEqualTo(0)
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
}
