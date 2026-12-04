package maestro.orchestra

import maestro.TapStableBounds
import maestro.UiElement
import maestro.utils.network.XCUITestServerError

/**
 * tapWhenReady's first half: wait until an element is there, enabled and not moving, and answer with
 * its LATEST position so the caller can tap it at once. Two consecutive reads must agree. Each read
 * follows the last directly; there is no pause.
 */
internal class ReadyWait(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {

    sealed interface Outcome
    /** [lastReadMs]: how long the deciding read took, i.e. how old the position can be when it is answered. */
    data class Ready(val element: UiElement, val reads: Int, val elapsedMs: Long, val lastReadMs: Long) : Outcome
    data class NotReady(val why: String, val elapsedMs: Long) : Outcome

    /**
     * [read] looks the element up, waiting up to the given ms for it to appear. [onFirstSeen] runs once,
     * when it is first seen, BEFORE the reads that decide the tap: whatever it costs is not in the gap.
     */
    fun await(
        timeoutMs: Long,
        needsEnabled: Boolean,
        onFirstSeen: () -> Unit = {},
        read: (waitMs: Long) -> UiElement?,
    ): Outcome {
        val startMs = nowMs()
        var previous: UiElement? = null
        var seen = false
        var reads = 0
        while (true) {
            var miss: XCUITestServerError.TransientIssue? = null
            val waitMs = if (previous == null) (timeoutMs - (nowMs() - startMs)).coerceAtLeast(0) else 0
            val readStartMs = nowMs()
            val current = try {
                read(waitMs)?.also {
                    if (!seen) {
                        onFirstSeen()
                        seen = true
                    }
                }
            } catch (e: XCUITestServerError.TransientIssue) {
                // the driver could not answer: ask again within the same timeout, never "not found"
                miss = e
                null
            }
            reads++
            val readMs = nowMs() - readStartMs
            val why: String
            if (current == null) {
                why = if (seen) "it disappeared again" else "it was not found"
            } else {
                val enabled = !needsEnabled || current.isEnabled()
                val still = previous?.let { TapStableBounds.agree(it.bounds, current.bounds) } ?: false
                if (enabled && still) return Ready(current, reads, nowMs() - startMs, readMs)
                why = if (!enabled) "it stayed disabled" else "it was not still yet (last seen at ${current.bounds}, before that ${previous?.bounds ?: "nowhere"})"
            }
            // first seen as the time ran out: one more read decides it, nothing has been tapped yet
            val firstSighting = current != null && previous == null
            previous = current
            val elapsedMs = nowMs() - startMs
            if (elapsedMs >= timeoutMs && !firstSighting) {
                miss?.let { throw it }
                return NotReady(why, elapsedMs)
            }
        }
    }

    private fun UiElement.isEnabled() =
        (treeNode.enabled ?: treeNode.attributes["enabled"]?.toBooleanStrictOrNull()) != false
}
