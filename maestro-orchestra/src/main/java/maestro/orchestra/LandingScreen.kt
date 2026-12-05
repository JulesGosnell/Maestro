package maestro.orchestra

import maestro.Point
import maestro.TreeNode
import maestro.UiElement.Companion.toUiElementOrNull

/**
 * When a tap's result never comes, say where the tap actually took the app: the labels on the screen
 * in reading order, and the element under the tap point. Built from a read the caller already has, so
 * it costs nothing on a pass. Diagnostics only: it never decides pass or fail.
 */
internal object LandingScreen {

    private const val MAX_LABELS = 8

    fun describe(root: TreeNode, point: Point): String =
        "the screen shows ${shows(root)}; at the tap point: ${atPoint(root, point) ?: "nothing labelled"}"

    /** Up to [MAX_LABELS] distinct labels, top to bottom, then left to right. */
    fun shows(root: TreeNode): String {
        val labels = labelled(root)
            .sortedWith(compareBy({ it.second.y }, { it.second.x }))
            .map { it.first }
            .distinct()
        val shown = labels.take(MAX_LABELS).joinToString(", ")
        return if (labels.size > MAX_LABELS) "[$shown, …]" else "[$shown]"
    }

    /** The smallest labelled element whose bounds contain [point]. */
    fun atPoint(root: TreeNode, point: Point): String? =
        labelled(root)
            .filter { (_, b) -> point.x >= b.x && point.x < b.x + b.width && point.y >= b.y && point.y < b.y + b.height }
            .minByOrNull { (_, b) -> b.width.toLong() * b.height }
            ?.first

    private fun labelled(root: TreeNode) = root.aggregate().mapNotNull { node ->
        val label = label(node) ?: return@mapNotNull null
        val bounds = node.toUiElementOrNull()?.bounds ?: return@mapNotNull null
        if (bounds.width <= 0 || bounds.height <= 0) null else label to bounds
    }

    private fun label(node: TreeNode): String? {
        val a = node.attributes
        a["resource-id"]?.takeIf { it.isNotBlank() }?.let { return it }
        val words = a["text"]?.takeIf { it.isNotBlank() } ?: a["accessibilityText"]?.takeIf { it.isNotBlank() }
        return words?.let { "\"" + it.replace(Regex("\\s+"), " ").take(40) + "\"" }
    }
}
