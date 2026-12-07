package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import maestro.Bounds
import maestro.TreeNode
import org.junit.jupiter.api.Test

/** norn#512 (2): the Progress line's bounds evidence. */
class ProgressBoundsTest {

    private fun n(id: String, x0: Int, y0: Int, x1: Int, y1: Int, children: List<TreeNode> = emptyList(), scrollable: Boolean = false, text: String? = null) =
        TreeNode(attributes = mutableMapOf("resource-id" to id, "bounds" to "[$x0,$y0][$x1,$y1]").apply {
            if (scrollable) put("scrollable", "true"); if (text != null) put("text", text)
        }, children = children)

    private val label = n("", 20, 710, 200, 730, text = "Header label")
    private val header = n("section-header", 0, 700, 1080, 800, children = listOf(label))
    private val band = n("sticky-band", 0, 760, 1080, 900, text = "A very long sticky band title that is truncated")
    private val list = n("list", 0, 200, 1080, 760, scrollable = true, children = listOf(header))
    private fun root(vararg extra: TreeNode) = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][1080,2000]"), children = listOf(list) + extra)

    @Test
    fun `partial match against the container, and the band overlapping it - not its ancestors or descendants`() {
        val line = ProgressBounds.describe(root(band), header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000)
        assertThat(line).isEqualTo(
            "container=[0,200][1080,760] partial=[0,700][1080,800] visible=60% basis=container " +
                "overlaps=[id=sticky-band text=\"A very long sticky band …\" [0,760][1080,900]]"
        )
    }

    @Test
    fun `no container - basis is the window`() {
        val r = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][375,812]"), children = listOf(n("row", 0, 700, 375, 900)))
        val line = ProgressBounds.describe(r, r.children[0], Bounds(0, 700, 375, 200), 1.0, 375, 812)
        assertThat(line).isEqualTo("container=none partial=[0,700][375,900] visible=56% basis=window overlaps=none")
    }

    @Test
    fun `overlaps are capped and the rest counted`() {
        val bands = (0 until 7).map { n("b$it", 0, 700 + it, 1080, 710 + it) }
        val line = ProgressBounds.describe(root(*bands.toTypedArray()), header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000)
        assertThat(line).endsWith("id=b4 [0,704][1080,714]] +2 more")
    }

    @Test
    fun `no target`() {
        assertThat(ProgressBounds.describe(root(), null, null, 1.0, 1080, 2000)).isEqualTo("container=[0,200][1080,760] partial=none overlaps=none")
    }
}
