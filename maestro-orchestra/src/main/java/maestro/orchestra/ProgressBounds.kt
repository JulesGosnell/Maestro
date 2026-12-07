package maestro.orchestra

import maestro.Bounds
import maestro.ScrollEnd
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull

/**
 * norn#512 (2): evidence for each progress-bounded swipe, logging only. Says what the loop decided
 * on, what the search is clipped by (the container), how much of a partially visible target shows
 * and against what, and what overlaps the target that is neither its ancestor nor its descendant
 * (a band covering it is occlusion, not clipping).
 */
object ProgressBounds {

    const val MAX_OVERLAPS = 5
    private const val LABEL_MAX = 24

    /** The loop's own visibility verdict: raw window fraction, #506 fixed-clear fraction (if any), and the one it used. */
    data class Decision(val raw: Double, val fixedClear: Double?, val decided: Double)

    /**
     * @param root the current full read
     * @param target the element the selector matched (before this read's swipe), or null
     * @param threshold the visibility threshold (0..1); a target below it is "partial"
     * @param decision what the loop decided on for [target]
     * @param android Android reports bounds clipped to the container: a shrunken height is the clipping
     * @param heights per target, the largest height seen so far (updated here)
     * @param androidApi the device API level when known. Clipping to the container is proven by a real
     * dump on API 28 only (test fixture norn512/android-clipped-row.xml); any other level is labelled
     * clipped(unproven) so the line is not read as evidence.
     * @param preSwipe the line is logged after a swipe: [decision] was made on the read before it, and says so
     */
    fun describe(
        root: TreeNode, target: TreeNode?, targetBounds: Bounds?, threshold: Double, width: Int, height: Int,
        decision: Decision? = null, android: Boolean = false, heights: MutableMap<String, Int> = mutableMapOf(),
        androidApi: Int? = null,
        preSwipe: Boolean = false,
    ): String {
        val container = ScrollEnd.scrollContainer(root)?.toUiElementOrNull()?.bounds
        val sb = StringBuilder(if (container != null) "container=${fmt(container)}" else "container=none")
        if (decision != null) {
            sb.append(" ${if (preSwipe) "decided(pre-swipe)" else "decided"}=${pct(decision.decided)} (raw=${pct(decision.raw)}, fixed-clear=${decision.fixedClear?.let { pct(it) } ?: "n/a"})")
        }
        if (target == null || targetBounds == null) return sb.append(" partial=none overlaps=none").toString()

        // After a swipe the target moved: re-find it in this read.
        var path = pathTo(root, target, targetBounds)
        var tb = targetBounds
        var stale = ""
        if (path == null) {
            val hit = refind(root, target)
            if (hit != null) {
                tb = hit.toUiElementOrNull()!!.bounds
                path = pathTo(root, hit, tb)
            } else stale = " (pre-swipe, not re-found)"
        }
        val basisName = if (container != null) "container" else "window"
        var geom = fraction(tb, container ?: Bounds(0, 0, width, height))
        var clip = ""
        var geomText = pct(geom)
        if (android) {
            val clipped = if (androidApi == 28) "clipped" else "clipped(unproven)"
            val key = key(target)
            val max = maxOf(heights[key] ?: 0, tb.height)
            heights[key] = max
            val flush = container != null && (tb.y == container.y || tb.y + tb.height == container.y + container.height)
            if (stale.isEmpty() && tb.height < max) {
                geom = tb.height.toDouble() / max
                geomText = pct(geom)
                clip = " bounds=$clipped height=${tb.height}/$max"
            } else if (stale.isEmpty() && flush) {
                // flush with the container edge, no taller height seen: may be cut, the fraction is unknown
                geomText = "unknown"
                clip = " bounds=$clipped(edge) height=${tb.height}/?"
            } else clip = " bounds=unclipped"
        }
        val what = when {
            geomText == "unknown" -> "partial=unknown target=${fmt(tb)}"
            geom < threshold -> "partial=${fmt(tb)}"
            else -> "partial=none target=${fmt(tb)}"
        }
        sb.append(" $what geom=$geomText basis=$basisName$clip$stale")

        // path known: the target's ancestors and descendants. Unknown: the container and its own ancestors only
        // (they hold the target's list); anything else that holds the target is listed, tagged presumed-ancestor,
        // so a full-screen scrim is never silently dropped.
        val excluded: Set<TreeNode> = path?.let { (it + it.last().children.flatMap { c -> c.aggregate() }).toSet() }
            ?: ScrollEnd.scrollContainer(root)?.let { c -> pathTo(root, c, c.toUiElementOrNull()!!.bounds)?.toSet() } ?: emptySet()
        val overlaps = root.aggregate().drop(1).mapNotNull { n ->
            if (n in excluded) return@mapNotNull null
            val b = n.toUiElementOrNull()?.bounds ?: return@mapNotNull null
            if (intersectArea(b, tb) <= 0L) return@mapNotNull null
            var tag = ""
            if (path == null) {
                if (contains(b, tb)) tag = " presumed-ancestor" else if (contains(tb, b)) tag = " presumed-descendant"
            }
            "${label(n)} ${fmt(b)}$tag"
        }
        if (overlaps.isEmpty()) sb.append(" overlaps=none")
        else {
            sb.append(" overlaps=[").append(overlaps.take(MAX_OVERLAPS).joinToString("; ")).append("]")
            if (overlaps.size > MAX_OVERLAPS) sb.append(" +${overlaps.size - MAX_OVERLAPS} more")
        }
        return sb.toString()
    }

    fun fraction(target: Bounds, basis: Bounds): Double {
        val area = target.width.toLong() * target.height
        if (area <= 0L) return 0.0
        return intersectArea(target, basis).toDouble() / area
    }

    /** id + text when unique; else id alone when exactly one node has it; else null (stale). */
    private fun refind(root: TreeNode, target: TreeNode): TreeNode? {
        val id = target.attributes["resource-id"].orEmpty()
        val text = target.attributes["text"].orEmpty()
        val all = root.aggregate().filter { it.toUiElementOrNull() != null }
        if (id.isNotBlank() || text.isNotBlank()) {
            all.filter { it.attributes["resource-id"].orEmpty() == id && it.attributes["text"].orEmpty() == text }
                .singleOrNull()?.let { return it }
        }
        if (id.isNotBlank()) return all.filter { it.attributes["resource-id"] == id }.singleOrNull()
        return null
    }

    internal fun key(n: TreeNode) = "${n.attributes["resource-id"].orEmpty()}|${n.attributes["text"].orEmpty()}|${n.attributes["class"].orEmpty()}"
    private fun pct(f: Double) = "%.0f%%".format(f * 100)

    private fun label(n: TreeNode): String {
        val a = n.attributes
        val id = a["resource-id"]?.takeIf { it.isNotBlank() }
        val text = (a["text"]?.takeIf { it.isNotBlank() } ?: a["accessibilityText"]?.takeIf { it.isNotBlank() })
            ?.let { if (it.length > LABEL_MAX) it.take(LABEL_MAX) + "…" else it }
        return listOfNotNull(id?.let { "id=$it" }, text?.let { "text=\"$it\"" }).joinToString(" ").ifEmpty { "(unlabelled)" }
    }

    /** Root-to-target path, by identity or by bounds + id + text (the target may come from another read). */
    private fun pathTo(node: TreeNode, target: TreeNode, bounds: Bounds): List<TreeNode>? {
        if (node === target || same(node, target, bounds)) return listOf(node)
        for (c in node.children) pathTo(c, target, bounds)?.let { return listOf(node) + it }
        return null
    }

    private fun same(a: TreeNode, b: TreeNode, bounds: Bounds): Boolean =
        a.toUiElementOrNull()?.bounds == bounds &&
            a.attributes["resource-id"] == b.attributes["resource-id"] &&
            a.attributes["text"] == b.attributes["text"]

    private fun fmt(b: Bounds) = "[${b.x},${b.y}][${b.x + b.width},${b.y + b.height}]"

    private fun contains(o: Bounds, i: Bounds) =
        i.x >= o.x && i.y >= o.y && i.x + i.width <= o.x + o.width && i.y + i.height <= o.y + o.height

    private fun intersectArea(a: Bounds, b: Bounds): Long {
        val w = minOf(a.x + a.width, b.x + b.width) - maxOf(a.x, b.x)
        val h = minOf(a.y + a.height, b.y + b.height) - maxOf(a.y, b.y)
        return if (w > 0 && h > 0) w.toLong() * h else 0L
    }
}
