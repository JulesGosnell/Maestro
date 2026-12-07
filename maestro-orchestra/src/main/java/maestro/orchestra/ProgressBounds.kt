package maestro.orchestra

import maestro.Bounds
import maestro.ScrollEnd
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull

/**
 * norn#512 (2): evidence for each progress-bounded swipe, logging only. Says what the search is
 * clipped by (the container), how much of a partially visible target shows and against what, and
 * what overlaps the target that is neither its ancestor nor its descendant (a band covering it is
 * occlusion, not clipping).
 */
object ProgressBounds {

    const val MAX_OVERLAPS = 5
    private const val LABEL_MAX = 24

    /**
     * @param root the current full read
     * @param target the element the selector matched, or null
     * @param targetBounds its bounds
     * @param threshold the visibility threshold (0..1); a target at or above it is not "partial"
     */
    fun describe(root: TreeNode, target: TreeNode?, targetBounds: Bounds?, threshold: Double, width: Int, height: Int): String {
        val container = ScrollEnd.scrollContainer(root)?.toUiElementOrNull()?.bounds
        val sb = StringBuilder()
        sb.append(if (container != null) "container=${fmt(container)}" else "container=none")
        if (target == null || targetBounds == null) {
            sb.append(" partial=none overlaps=none")
            return sb.toString()
        }
        // After a swipe the target moved: re-find it in this read by its id + text (unique), else say the bounds are stale.
        var path = pathTo(root, target, targetBounds)
        var tb: Bounds = targetBounds
        var stale = ""
        if (path == null) {
            val key = target.attributes["resource-id"].orEmpty() to target.attributes["text"].orEmpty()
            val hits = if (key.first.isBlank() && key.second.isBlank()) emptyList() else root.aggregate().filter {
                (it.attributes["resource-id"].orEmpty() to it.attributes["text"].orEmpty()) == key && it.toUiElementOrNull() != null
            }
            if (hits.size == 1) {
                tb = hits[0].toUiElementOrNull()!!.bounds
                path = pathTo(root, hits[0], tb)
            } else stale = " (pre-swipe, not re-found)"
        }
        val targetBounds = tb
        val basisName = if (container != null) "container" else "window"
        val basis = container ?: Bounds(0, 0, width, height)
        val fraction = fraction(targetBounds, basis)
        val pct = "%.0f".format(fraction * 100)
        if (fraction < threshold) sb.append(" partial=${fmt(targetBounds)} visible=$pct% basis=$basisName$stale")
        else sb.append(" partial=none target=${fmt(targetBounds)} visible=$pct% basis=$basisName$stale")

        val excluded: Set<TreeNode> = if (path != null) {
            (path + path.last().children.flatMap { it.aggregate() }).toSet()
        } else emptySet()
        val overlaps = root.aggregate().drop(1).mapNotNull { n ->
            if (n in excluded) return@mapNotNull null
            val b = n.toUiElementOrNull()?.bounds ?: return@mapNotNull null
            if (path == null && (contains(b, targetBounds) || contains(targetBounds, b))) return@mapNotNull null
            if (intersectArea(b, targetBounds) <= 0L) return@mapNotNull null
            "${label(n)} ${fmt(b)}"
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
