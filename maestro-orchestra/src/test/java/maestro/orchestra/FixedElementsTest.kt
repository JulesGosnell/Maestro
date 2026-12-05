package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import maestro.Bounds
import maestro.TreeNode
import org.junit.jupiter.api.Test

/** norn#506 (b): what stays put while a list scrolls covers the list. */
class FixedElementsTest {

    private fun n(id: String, x0: Int, y0: Int, x1: Int, y1: Int, children: List<TreeNode> = emptyList()) =
        TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[$x0,$y0][$x1,$y1]"), children = children)
    private fun screen(vararg nodes: TreeNode) = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][375,812]"), children = nodes.toList())

    // iOS 11 Pro, run 47508196374: rows move, the tab bar (from y=727) stays.
    private val tab = n("tab-clients", 150, 727, 225, 778)
    private val before = screen(n("app", 0, 0, 375, 812), n("row-a", 16, 300, 359, 375), n("row-b", 16, 400, 359, 475), tab)
    private val after = screen(n("app", 0, 0, 375, 812), n("row-a", 16, 100, 359, 175), n("row-b", 16, 200, 359, 275), n("row-c", 16, 704, 359, 779), tab)

    @Test
    fun `an element that stays put while others move is fixed`() {
        val fixed = FixedElements.learn(before, after)!!
        assertThat(fixed.map { it.label }).containsExactly("app", "tab-clients")
    }

    @Test
    fun `nothing moved - no set, so visibility is as today`() {
        assertThat(FixedElements.learn(before, before)).isNull()
    }

    @Test
    fun `a label seen twice on one screen is never fixed`() {
        val b = screen(n("Scheduled", 0, 300, 100, 320), n("Scheduled", 0, 600, 100, 620), n("row-a", 0, 300, 375, 400))
        val a = screen(n("Scheduled", 0, 300, 100, 320), n("Scheduled", 0, 900, 100, 920), n("row-a", 0, 0, 375, 100))
        assertThat(FixedElements.learn(b, a)).isEmpty()
    }

    @Test
    fun `a row under the tab bar is only partly clear - the container that holds it does not count`() {
        val fixed = FixedElements.learn(before, after)!!
        val row = n("row-c", 16, 704, 359, 779)
        // 23 of 75 rows of points are above the tab bar's top; the tab item covers 75 of 343 columns below that
        val clear = FixedElements.visibleFraction(Bounds(16, 704, 343, 75), row, fixed, 375, 812)
        assertThat(clear).isLessThan(1.0)
        assertThat(FixedElements.covering(Bounds(16, 704, 343, 75), row, fixed).map { it.label }).containsExactly("tab-clients")
    }

    @Test
    fun `the target itself, and its own descendants, never cover it - a pinned header stays visible`() {
        val title = n("header-title", 20, 50, 200, 80)
        val header = n("header", 0, 40, 375, 100, children = listOf(title))
        val b = screen(header, n("row-a", 0, 300, 375, 400))
        val a = screen(header, n("row-a", 0, 200, 375, 300))
        val fixed = FixedElements.learn(b, a)!!
        assertThat(fixed.map { it.label }).containsExactly("header", "header-title")
        assertThat(FixedElements.visibleFraction(Bounds(0, 40, 375, 60), header, fixed, 375, 812)).isEqualTo(1.0)
    }

    @Test
    fun `smithr review - the target's own scroll container stays put but never covers a row clipped at its edge`() {
        // the row sticks out of the bottom of a labelled container that does not move while its rows do
        val rowC = n("row-c", 0, 650, 375, 750)
        val b = screen(n("list", 0, 100, 375, 700, children = listOf(n("row-a", 0, 300, 375, 400))))
        val a = screen(n("list", 0, 100, 375, 700, children = listOf(n("row-a", 0, 200, 375, 300), rowC)))
        val fixed = FixedElements.learn(b, a)!!
        assertThat(fixed.map { it.label }).containsExactly("list")
        assertThat(FixedElements.covering(Bounds(0, 650, 375, 100), rowC, fixed, listOf(a))).isEmpty()
        assertThat(FixedElements.visibleFraction(Bounds(0, 650, 375, 100), rowC, fixed, 375, 812, listOf(a))).isEqualTo(1.0)
    }
}
