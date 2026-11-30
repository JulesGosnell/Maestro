package maestro

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** norn#492: the geometric end-of-list proof that lets centring finish without a count/time race. */
internal class ScrollEndTest {

    private fun node(bounds: String, id: String? = null, scrollable: Boolean = false, vararg children: TreeNode) = TreeNode(
        attributes = mutableMapOf("bounds" to bounds).apply {
            if (id != null) put("resource-id", id)
            if (scrollable) put("scrollable", "true")
        },
        children = children.toList(),
    )

    // artha run 46313301785's profile screen at its end: the viewport [0,264][1080,1598], Sign Out
    // [48,1266][1032,1427], and nothing touching the viewport's bottom edge.
    private val signOut = node("[48,1266][1032,1427]", "button-sign-out")
    private fun profileAtEnd(target: TreeNode = signOut) = node(
        "[0,0][1080,1920]", null, false,
        node("[0,264][1080,1598]", null, true,
            node("[48,300][1032,1200]", "account-card"),
            target,
        ),
        node("[0,1598][1080,1776]", "tab-bar"),
    )

    @Test
    fun `a target fully inside a container whose content ends inside the viewport is at the end`() {
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(profileAtEnd(), signOut, SwipeDirection.UP)).isTrue()
    }

    @Test
    fun `more content - a child clipped at the leading edge - is not an end (stalled gesture)`() {
        val root = node(
            "[0,0][1080,1920]", null, false,
            node("[0,264][1080,1598]", null, true,
                signOut,
                node("[48,1450][1032,1598]", "next-row-clipped"),
            ),
        )
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, signOut, SwipeDirection.UP)).isFalse()
    }

    @Test
    fun `a clipped control - its edge on the viewport edge - is never fully visible`() {
        // run 46308340249: the quiet-hours switch, scored 100% visible while half under the tab bar
        val switch = node("[844,1549][984,1596]", "switch-quiet-hours-enabled")
        val root = node(
            "[0,0][1080,1920]", null, false,
            node("[0,264][1080,1596]", null, true, node("[48,300][1032,1400]", "card"), switch),
        )
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, switch, SwipeDirection.UP)).isFalse()
    }

    @Test
    fun `no scrollable ancestor (iOS) proves nothing`() {
        val root = node("[0,0][1080,1920]", null, false, node("[0,264][1080,1598]", null, false, signOut))
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, signOut, SwipeDirection.UP)).isFalse()
    }

    @Test
    fun `a target from another dump (near-side one-node hierarchy) is matched by bounds and id`() {
        val fromNearSide = node("[48,1266][1032,1427]", "button-sign-out")
        assertThat(fromNearSide).isNotSameInstanceAs(signOut)
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(profileAtEnd(), fromNearSide, SwipeDirection.UP)).isTrue()
    }

    @Test
    fun `the leading edge follows the swipe - at the bottom is not at the top`() {
        // content touches the TOP edge, so scrolling towards the top is not at its end
        val root = node(
            "[0,0][1080,1920]", null, false,
            node("[0,264][1080,1598]", null, true, node("[48,264][1032,900]", "header-clipped"), signOut),
        )
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, signOut, SwipeDirection.DOWN)).isFalse()
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, signOut, SwipeDirection.UP)).isTrue()
    }

    @Test
    fun `KNOWN LIMIT - unmaterialised logical rows are invisible to the proof, so only visibility is claimed`() {
        // loki's negative case: a stalled swipe on a virtualised list whose last MATERIALISED row sits
        // inside the viewport while more logical rows exist but are absent from the a11y tree. The
        // hierarchy is identical to a true end, so the proof says true. The caller's guarantee is only
        // that the target is fully visible (strictly inside the viewport), which holds here too.
        val lastMaterialised = node("[48,1440][1032,1540]", "row-41")
        val root = node(
            "[0,0][1080,1920]", null, false,
            node("[0,264][1080,1598]", null, true, signOut, lastMaterialised),
        )
        assertThat(ScrollEnd.isTargetFullyVisibleAtEnd(root, signOut, SwipeDirection.UP)).isTrue()
    }
}
