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
            "container=[0,200][1080,760] partial=[0,700][1080,800] geom=60% basis=container " +
                "overlaps=[id=sticky-band text=\"A very long sticky band …\" [0,760][1080,900]]"
        )
    }

    @Test
    fun `no container - basis is the window`() {
        val r = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][375,812]"), children = listOf(n("row", 0, 700, 375, 900)))
        val line = ProgressBounds.describe(r, r.children[0], Bounds(0, 700, 375, 200), 1.0, 375, 812)
        assertThat(line).isEqualTo("container=none partial=[0,700][375,900] geom=56% basis=window overlaps=none")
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

    @Test
    fun `B1 - the decision the loop used is logged beside the geometry`() {
        val line = ProgressBounds.describe(root(), header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000,
            decision = ProgressBounds.Decision(raw = 1.0, fixedClear = 0.4, decided = 0.4))
        assertThat(line).contains("container=[0,200][1080,760] decided=40% (raw=100%, fixed-clear=40%) partial=[0,700][1080,800] geom=60%")
        val after = ProgressBounds.describe(root(), header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000,
            decision = ProgressBounds.Decision(raw = 1.0, fixedClear = 0.4, decided = 0.4), preSwipe = true)
        assertThat(after).contains(" decided(pre-swipe)=40% (raw=100%, fixed-clear=40%)")
    }

    @Test
    fun `B2 - Android, a height smaller than the largest seen is clipping - fraction is now over max, labelled unproven`() {
        fun r(y0: Int, y1: Int) = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][1080,2000]"), children = listOf(
            n("list", 0, 200, 1080, 1700, scrollable = true, children = listOf(n("hdr", 0, y0, 1080, y1)))))
        val heights = mutableMapOf<String, Int>()
        val full = r(1000, 1200)
        assertThat(ProgressBounds.describe(full, full.children[0].children[0], Bounds(0, 1000, 1080, 200), 1.0, 1080, 2000, android = true, heights = heights))
            .contains("partial=none target=[0,1000][1080,1200] geom=100% basis=container bounds=unclipped")
        // clipped by the container top: a 50-high rect wholly inside it
        val clipped = r(200, 250)
        assertThat(ProgressBounds.describe(clipped, clipped.children[0].children[0], Bounds(0, 200, 1080, 50), 1.0, 1080, 2000, android = true, heights = heights))
            .contains("partial=[0,200][1080,250] geom=25% basis=container bounds=clipped(unproven) height=50/200")
    }

    /** A minimal faithful copy of AndroidDriver.mapHierarchy: the attributes Maestro keeps, children in order. */
    private fun androidDump(name: String): TreeNode {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(javaClass.getResourceAsStream(name)!!)
        fun map(e: org.w3c.dom.Element): TreeNode {
            val a = mutableMapOf<String, String>()
            mapOf("text" to "text", "content-desc" to "accessibilityText", "resource-id" to "resource-id", "clickable" to "clickable",
                "bounds" to "bounds", "enabled" to "enabled", "scrollable" to "scrollable", "class" to "class")
                .forEach { (x, k) -> if (e.hasAttribute(x)) a[k] = e.getAttribute(x) }
            val kids = (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<org.w3c.dom.Element>().map { map(it) }
            return TreeNode(attributes = a, children = kids)
        }
        return map(doc.documentElement)
    }

    /** The row holding the "Sound" title: the ancestor with the row's own bounds. */
    private fun soundRow(root: TreeNode): TreeNode {
        fun path(n: TreeNode): List<TreeNode>? = if (n.attributes["text"] == "Sound") listOf(n)
            else n.children.firstNotNullOfOrNull { c -> path(c)?.let { listOf(n) + it } }
        return path(root)!!.first { it.attributes["bounds"] == "[0,1650][1080,1776]" }
    }

    @Test
    fun `B2 - real Android API 28 dump - the Sound row cut by the RecyclerView is clipped, 126 of 216`() {
        val root = androidDump("/norn512/android-clipped-row.xml")
        val row = soundRow(root)
        val b = Bounds(0, 1650, 1080, 126)
        // a prior full height of this row is known (216, as the Display row shows a whole row)
        val known = mutableMapOf(ProgressBounds.key(row) to 216)
        assertThat(ProgressBounds.describe(root, row, b, 1.0, 1080, 1920, android = true, heights = known, androidApi = 28))
            .contains("container=[0,312][1080,1776] partial=[0,1650][1080,1776] geom=58% basis=container bounds=clipped height=126/216")
        // no prior height: flush with the container bottom, so it is NOT claimed 100%
        val line = ProgressBounds.describe(root, row, b, 1.0, 1080, 1920, android = true, androidApi = 28)
        assertThat(line).contains("partial=unknown target=[0,1650][1080,1776] geom=unknown basis=container bounds=clipped(edge) height=126/?")
        assertThat(line).doesNotContain("geom=100%")
    }

    @Test
    fun `c - path unknown - a full-screen scrim is listed as presumed-ancestor, the container and its ancestors are dropped`() {
        val scrim = n("scrim", 0, 0, 1080, 2000)
        val stranger = n("other-header", 0, 700, 1080, 800, text = "Other")
        val line = ProgressBounds.describe(root(scrim), stranger, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000)
        // stranger is not in the tree; header (same bounds) is presumed-ancestor, list holds the container -> dropped
        assertThat(line).contains("id=scrim [0,0][1080,2000] presumed-ancestor")
        assertThat(line).doesNotContain("id=list ")
    }

    @Test
    fun `d - re-find falls back to id alone when it is unique, else stale`() {
        val moved = n("section-header", 0, 300, 1080, 400, text = "Renamed")
        val r = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][1080,2000]"), children = listOf(n("list", 0, 200, 1080, 760, scrollable = true, children = listOf(moved))))
        assertThat(ProgressBounds.describe(r, header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000))
            .contains("partial=none target=[0,300][1080,400] geom=100% basis=container overlaps=none")
        val twice = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][1080,2000]"), children = listOf(moved, n("section-header", 0, 500, 1080, 600, text = "Other")))
        assertThat(ProgressBounds.describe(twice, header, Bounds(0, 700, 1080, 100), 1.0, 1080, 2000)).contains("(pre-swipe, not re-found)")
    }
}
