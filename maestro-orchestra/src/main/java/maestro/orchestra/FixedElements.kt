package maestro.orchestra

import maestro.Bounds
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull

/**
 * norn#506 (b), agreed with smithr 2026-12-05: what stays put while a list scrolls (a tab bar, a header)
 * covers the list, so a row under it is not visible. Neither platform says which elements are fixed, and
 * hierarchy order is not draw order, so it is learned from a swipe: a labelled element whose bounds are
 * IDENTICAL before and after a swipe that MOVED other labelled elements is fixed.
 *
 * Errs towards today's behaviour, never towards a false red: no movement, no set; a label seen twice
 * on one screen is ignored (two rows can share a text); an element that contains the target, or IS the
 * target, never covers it. Retired by a hit-test once the iOS runner can be rebuilt (smithr#1541).
 */
internal object FixedElements {

    data class Fixed(val label: String, val bounds: Bounds)

    /**
     * The fixed elements across one swipe, or null when no labelled element MOVED. Moved means translated:
     * same size, new place. A resize (a status label whose text changed) is not movement (norn#517): on a
     * screen that does not scroll everything stays put, and a sibling row would be learned as a cover.
     */
    fun learn(before: TreeNode, after: TreeNode): List<Fixed>? {
        val was = unique(before)
        val now = unique(after)
        val common = now.keys.intersect(was.keys)
        val moved = common.any { moved(was[it]!!, now[it]!!) }
        if (!moved) return null
        return common.filter { was[it] == now[it] }.map { Fixed(it, now[it]!!) }
    }

    /**
     * The visible fraction of [target] on a [width] x [height] screen, not counting what [fixed] covers.
     * The target itself and anything containing it are not covers.
     */
    fun visibleFraction(target: Bounds, targetNode: TreeNode, fixed: List<Fixed>, width: Int, height: Int, screens: List<TreeNode> = emptyList()): Double {
        val area = target.width.toLong() * target.height
        if (area <= 0) return 0.0
        val clip = intersect(target, Bounds(0, 0, width, height)) ?: return 0.0
        val covers = covering(target, targetNode, fixed, screens).mapNotNull { intersect(clip, it.bounds) }
        return (clip.area() - unionArea(covers)).toDouble() / area
    }

    /**
     * The fixed elements that cover part of [target]: never the target itself or one of its own
     * descendants (a pinned header and its title), never an element that contains it, and never one of
     * its ancestors in any of [screens] (full reads): a scroll container stays put while its rows move,
     * and a row clipped at its edge is NOT inside its bounds (smithr review).
     */
    fun covering(target: Bounds, targetNode: TreeNode, fixed: List<Fixed>, screens: List<TreeNode> = emptyList()): List<Fixed> {
        val own = targetNode.aggregate().mapNotNull { fixedOf(it) }.toSet()
        val key = fixedOf(targetNode)
        val ancestors = if (key == null) emptySet() else screens.flatMap { ancestorsOf(it, key) }.toSet()
        return fixed.filter { f ->
            f !in own && f !in ancestors && f.bounds != target && !contains(f.bounds, target) && intersect(target, f.bounds) != null
        }
    }

    private fun fixedOf(node: TreeNode): Fixed? = label(node)?.let { l -> node.toUiElementOrNull()?.bounds?.let { Fixed(l, it) } }

    /** The labelled nodes on the path from [root] down to a node that is [target] (same label and bounds). */
    private fun ancestorsOf(root: TreeNode, target: Fixed): List<Fixed> {
        fun walk(node: TreeNode, path: List<TreeNode>): List<TreeNode>? {
            if (fixedOf(node) == target) return path
            for (child in node.children) walk(child, path + node)?.let { return it }
            return null
        }
        return walk(root, emptyList())?.mapNotNull { fixedOf(it) } ?: emptyList()
    }

    fun label(node: TreeNode): String? {
        val a = node.attributes
        return a["resource-id"]?.takeIf { it.isNotBlank() }
            ?: a["text"]?.takeIf { it.isNotBlank() }
            ?: a["accessibilityText"]?.takeIf { it.isNotBlank() }
    }

    private fun unique(root: TreeNode): Map<String, Bounds> {
        val all = root.aggregate().mapNotNull { n ->
            val l = label(n) ?: return@mapNotNull null
            val b = n.toUiElementOrNull()?.bounds ?: return@mapNotNull null
            if (b.width <= 0 || b.height <= 0) null else l to b
        }
        val counts = all.groupingBy { it.first }.eachCount()
        return all.filter { counts[it.first] == 1 }.toMap()
    }

    private fun moved(a: Bounds, b: Bounds) = a.width == b.width && a.height == b.height && (a.x != b.x || a.y != b.y)

    private fun Bounds.area() = width.toLong() * height

    private fun contains(outer: Bounds, inner: Bounds) =
        outer.x <= inner.x && outer.y <= inner.y && outer.x + outer.width >= inner.x + inner.width && outer.y + outer.height >= inner.y + inner.height

    private fun intersect(a: Bounds, b: Bounds): Bounds? {
        val x0 = maxOf(a.x, b.x); val y0 = maxOf(a.y, b.y)
        val x1 = minOf(a.x + a.width, b.x + b.width); val y1 = minOf(a.y + a.height, b.y + b.height)
        return if (x1 > x0 && y1 > y0) Bounds(x0, y0, x1 - x0, y1 - y0) else null
    }

    /** Area of the union of [rects], by coordinate compression: there are only a handful. */
    private fun unionArea(rects: List<Bounds>): Long {
        if (rects.isEmpty()) return 0
        val xs = rects.flatMap { listOf(it.x, it.x + it.width) }.distinct().sorted()
        val ys = rects.flatMap { listOf(it.y, it.y + it.height) }.distinct().sorted()
        var total = 0L
        for (i in 0 until xs.size - 1) for (j in 0 until ys.size - 1) {
            val cx = xs[i]; val cy = ys[j]
            if (rects.any { cx >= it.x && cx < it.x + it.width && cy >= it.y && cy < it.y + it.height }) {
                total += (xs[i + 1] - xs[i]).toLong() * (ys[j + 1] - ys[j])
            }
        }
        return total
    }
}
