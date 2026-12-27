package maestro.orchestra

import maestro.utils.network.XCUITestServerError
import org.slf4j.LoggerFactory

/**
 * A read the driver could not answer ([XCUITestServerError.TransientIssue]) is a miss, not an answer: ask
 * again. For READS only: whatever is passed in may run more than once, so a gesture inside must guard itself.
 *
 * Misses may go on for [limitMs], counted from the start of the first missed read; there is always at least
 * one more read, also with a limit of 0. Still missing after that: the miss itself is thrown, so a fault that lasts is never hidden
 * and never turned into "not found" or "nothing moved". Any other error is thrown at once.
 *
 * artha main 52020880939: one miss on the read before a swipe (the keyboard's process was going away while its
 * status bars were read) ended the test, although every other lookup asks again.
 */
internal class ReadAgain(private val limitMs: Long) {

    /** Time spent on misses, the missed reads' own included. A caller timing the SCREEN must not count it. */
    var missedMs = 0L
        private set

    fun <T> read(what: String, block: () -> T): T {
        val startNs = System.nanoTime() // of the first read: if it misses, the time it took is missed time too
        var misses = 0
        while (true) {
            val beforeThisReadMs = msSince(startNs)
            try {
                return block().also { if (misses > 0) missedMs += beforeThisReadMs }
            } catch (miss: XCUITestServerError.TransientIssue) {
                val sinceMs = msSince(startNs)
                misses++
                if (misses > 1 && sinceMs >= limitMs) {
                    logger.warn("[DriverIssues] scroll: $what missed $misses times in $sinceMs ms (limit $limitMs ms); giving up")
                    throw miss
                }
                logger.warn("[DriverIssues] scroll: $what missed (#$misses, $sinceMs of $limitMs ms); reading again")
                Thread.sleep(POLL_MS)
            }
        }
    }

    private fun msSince(ns: Long) = (System.nanoTime() - ns) / 1_000_000

    private companion object {
        const val POLL_MS = 100L
        val logger = LoggerFactory.getLogger(ReadAgain::class.java)
    }
}
