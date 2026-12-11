package maestro

import maestro.UiElement.Companion.toUiElementOrNull

/**
 * norn#492: is [target] at a PROVEN end of its scrollable container, fully inside it?
 *
 * `scrollUntilVisible` with `centerElement` could never finish for an element that sits at the end
 * of a list but outside the "near centre" band: the list cannot move it, and the only way out was a
 * try COUNT that raced the command's time bound (artha run 46313301785: Sign Out centre 1346 vs a
 * 1344 band, timed out one check before the fallback).
 *
 * An unchanged hierarchy after a swipe proves only that nothing moved (a boundary, or a stalled or
 * misdirected gesture). The END is proven GEOMETRICALLY instead, independent of the gesture:
 *  - the target's nearest scrollable ancestor (Android `scrollable=true`) is the viewport;
 *  - no rendered descendant of that viewport touches or crosses the viewport edge being scrolled
 *    towards. Android reports descendants CLIPPED to the viewport, so a list with more content
 *    always has a child touching that edge; at a real end the last child sits strictly inside it;
 *  - the target itself is strictly inside the viewport on that axis, so it is not clipped. A
 *    control whose edge coincides with the viewport edge (run 46308340249's quiet-hours switch,
 *    half under the tab bar but scored 100% visible) is NOT fully visible.
 *
 * ⚠️ WHAT THIS PROVES (loki, norn#492): the PHYSICAL end at this instant, i.e. nothing is rendered past
 * the edge. It does NOT prove the LOGICAL end of a list. A virtualised or paginated list can hold more
 * rows that are not materialised in the a11y tree, and nothing in the hierarchy distinguishes that
 * (ACTION_SCROLL_FORWARD would, but uiautomator's dump does not carry actions). The guarantee callers
 * get is therefore only "the target is fully visible and the container cannot bring it closer now",
 * never "centred" and never "end of data".
 *
 * No scrollable ancestor found (iOS exposes none) ⇒ false: callers keep their existing behaviour.
 * Content ending exactly flush with the edge ⇒ false (conservative: never claims an end it cannot see).
 */
object ScrollEnd {

    fun isTargetFullyVisibleAtEnd(root: TreeNode, target: TreeNode, swipe: SwipeDirection): Boolean {
        val path = pathTo(root, target) ?: return false
        val viewportNode = path.dropLast(1).lastOrNull { it.attributes["scrollable"] == "true" } ?: return false
        val viewport = viewportNode.toUiElementOrNull()?.bounds ?: return false
        val targetBounds = target.toUiElementOrNull()?.bounds ?: return false

        if (!strictlyInside(targetBounds, viewport, swipe)) return false

        val descendants = viewportNode.children.flatMap { it.aggregate() }
            .mapNotNull { it.toUiElementOrNull()?.bounds }
            .filter { it.width > 0 && it.height > 0 }
        if (descendants.isEmpty()) return false

        return descendants.none { touchesLeadingEdge(it, viewport, swipe) }
    }

    /**
     * norn#526: Android reports node bounds CLIPPED to the scroll container, so a target flush with the
     * edge new content comes from may be a partly visible tail that reads as 100%. True when [target]'s
     * nearest scrollable ancestor in [root] has it touching that edge.
     */
    fun touchesContainerLeadingEdge(root: TreeNode, target: TreeNode, swipe: SwipeDirection): Boolean {
        val path = pathTo(root, target) ?: return false
        val viewportNode = path.dropLast(1).lastOrNull { it.attributes["scrollable"] == "true" } ?: return false
        val viewport = viewportNode.toUiElementOrNull()?.bounds ?: return false
        val targetBounds = target.toUiElementOrNull()?.bounds ?: return false
        return touchesLeadingEdge(targetBounds, viewport, swipe)
    }

    /**
     * norn#526: as [touchesContainerLeadingEdge], for the OPPOSITE edge (the one content leaves by): a target
     * already scrolled partly past it reads whole on Android.
     */
    fun touchesContainerTrailingEdge(root: TreeNode, target: TreeNode, swipe: SwipeDirection): Boolean =
        touchesContainerLeadingEdge(root, target, when (swipe) {
            SwipeDirection.UP -> SwipeDirection.DOWN
            SwipeDirection.DOWN -> SwipeDirection.UP
            SwipeDirection.LEFT -> SwipeDirection.RIGHT
            SwipeDirection.RIGHT -> SwipeDirection.LEFT
        })

    /** The edge new content would come from: a swipe UP scrolls DOWN, revealing the bottom. */
    private fun touchesLeadingEdge(b: Bounds, vp: Bounds, swipe: SwipeDirection): Boolean = when (swipe) {
        SwipeDirection.UP -> b.y + b.height >= vp.y + vp.height
        SwipeDirection.DOWN -> b.y <= vp.y
        SwipeDirection.LEFT -> b.x + b.width >= vp.x + vp.width
        SwipeDirection.RIGHT -> b.x <= vp.x
    }

    private fun strictlyInside(t: Bounds, vp: Bounds, swipe: SwipeDirection): Boolean = when (swipe) {
        SwipeDirection.UP, SwipeDirection.DOWN -> t.y > vp.y && t.y + t.height < vp.y + vp.height
        SwipeDirection.LEFT, SwipeDirection.RIGHT -> t.x > vp.x && t.x + t.width < vp.x + vp.width
    }

    /**
     * Root-to-target path. The target may come from a DIFFERENT dump (a near-side lookup returns a
     * one-node hierarchy), so it matches by identity or by bounds + resource-id + text.
     */
    private fun pathTo(node: TreeNode, target: TreeNode): List<TreeNode>? {
        if (node === target || sameNode(node, target)) return listOf(node)
        for (child in node.children) {
            pathTo(child, target)?.let { return listOf(node) + it }
        }
        return null
    }

    private fun sameNode(a: TreeNode, b: TreeNode): Boolean {
        val bounds = b.attributes["bounds"] ?: return false
        return a.attributes["bounds"] == bounds &&
            a.attributes["resource-id"] == b.attributes["resource-id"] &&
            a.attributes["text"] == b.attributes["text"]
    }

    // ── norn#493: progress-bounded search ───────────────────────────────────────────────────────────

    /** The container a search swipes: the largest-area scrollable node (Android), or null (iOS exposes none). */
    fun scrollContainer(root: TreeNode): TreeNode? =
        root.aggregate().filter { it.attributes["scrollable"] == "true" }
            .mapNotNull { n -> n.toUiElementOrNull()?.bounds?.let { n to it.width.toLong() * it.height } }
            .maxByOrNull { it.second }?.first

    /**
     * What a swipe must change to count as progress: every rendered node's bounds, id and text on the
     * WHOLE screen. Not the largest scrollable: under a modal that is the page BEHIND it, which never
     * moves while the modal's own list scrolls (norn#499, 0.150 proof: mar-refusal-reason).
     */
    fun signature(root: TreeNode): List<String> {
        return root.aggregate().drop(1).mapNotNull { n ->
            val b = n.attributes["bounds"] ?: return@mapNotNull null
            "$b|${n.attributes["resource-id"] ?: ""}|${n.attributes["text"] ?: ""}|${n.attributes["accessibilityText"] ?: ""}"
        }
    }

    /** First and last visible labels in the container (or root), for before/after evidence. */
    fun edgeLabels(root: TreeNode): Pair<String?, String?> {
        val scope = scrollContainer(root) ?: root
        val labels = scope.aggregate().mapNotNull { n ->
            (n.attributes["text"]?.takeIf { it.isNotBlank() } ?: n.attributes["accessibilityText"]?.takeIf { it.isNotBlank() })
        }
        return labels.firstOrNull() to labels.lastOrNull()
    }

    /**
     * Is the container at its PHYSICAL end in the swipe direction: nothing rendered touches the edge
     * new content would come from? null when there is no container (iOS): an end cannot be told apart
     * from a stall there.
     */
    fun containerAtEnd(root: TreeNode, swipe: SwipeDirection): Boolean? {
        val c = scrollContainer(root) ?: return null
        val vp = c.toUiElementOrNull()?.bounds ?: return null
        val descendants = c.children.flatMap { it.aggregate() }
            .mapNotNull { it.toUiElementOrNull()?.bounds }
            .filter { it.width > 0 && it.height > 0 }
        if (descendants.isEmpty()) return false
        return descendants.none { touchesLeadingEdge(it, vp, swipe) }
    }

    /**
     * norn#515 / artha 48810766498: did the list APPEND content while a target seen at [seen] went missing?
     * True only when (1) the scroll container's direct children before and after share at least one row
     * (the same list), (2) a child new after the swipe sits past every shared one in child order (appended,
     * not a spinner, toast or keyboard elsewhere), and (3) the shared rows' displacement keeps [seen] inside
     * the container: it was not thrown past an edge, so it was replaced or moved on by the new content.
     */
    fun appended(before: TreeNode, after: TreeNode, seen: Bounds, swipe: SwipeDirection): Boolean {
        val cb = scrollContainer(before) ?: return false
        val ca = scrollContainer(after) ?: return false
        val vp = ca.toUiElementOrNull()?.bounds ?: return false
        // A row is keyed by its id, class and the text of its whole SUBTREE: RecyclerView rows share one
        // resource-id and keep their text in descendants (smithr). A key seen twice is ambiguous: not evidence.
        fun key(n: TreeNode): String? {
            val id = n.attributes["resource-id"]?.takeIf { it.isNotBlank() }
            val text = n.aggregate().mapNotNull { d ->
                (d.attributes["text"]?.takeIf { it.isNotBlank() } ?: d.attributes["accessibilityText"]?.takeIf { it.isNotBlank() })
            }.joinToString("\u0001").takeIf { it.isNotEmpty() }
            if (id == null && text == null) return null
            return "${id ?: ""}|${n.attributes["class"] ?: ""}|${text ?: ""}"
        }
        fun rows(c: TreeNode): List<Pair<String, TreeNode>> {
            val keyed = c.children.mapNotNull { n -> key(n)?.let { it to n } }
            val dup = keyed.groupingBy { it.first }.eachCount().filterValues { it > 1 }.keys
            return keyed.filter { it.first !in dup }
        }
        val old = rows(cb).toMap()
        val now = rows(ca)
        val sharedIdx = now.indices.filter { now[it].first in old }
        if (sharedIdx.isEmpty()) return false
        val lastShared = sharedIdx.max()
        if (now.indices.none { it > lastShared && now[it].first !in old }) return false
        val vertical = swipe == SwipeDirection.UP || swipe == SwipeDirection.DOWN
        // displacement of a shared row clear of the container's edges (Android clips rows at the edges)
        val moves = sharedIdx.mapNotNull { i ->
            val a = now[i].second.toUiElementOrNull()?.bounds ?: return@mapNotNull null
            val b = old.getValue(now[i].first).toUiElementOrNull()?.bounds ?: return@mapNotNull null
            if (vertical && (a.y <= vp.y || a.y + a.height >= vp.y + vp.height)) return@mapNotNull null
            if (!vertical && (a.x <= vp.x || a.x + a.width >= vp.x + vp.width)) return@mapNotNull null
            if (vertical) a.y - b.y else a.x - b.x
        }
        val d = moves.sorted().getOrNull(moves.size / 2) ?: return false
        return if (vertical) seen.y + d + seen.height > vp.y && seen.y + d < vp.y + vp.height
        else seen.x + d + seen.width > vp.x && seen.x + d < vp.x + vp.width
    }
}
