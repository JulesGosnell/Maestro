package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import maestro.Point
import maestro.TreeNode
import org.junit.jupiter.api.Test

class LandingScreenTest {

    private fun n(bounds: String, vararg attrs: Pair<String, String>, children: List<TreeNode> = emptyList()) =
        TreeNode(attributes = (mapOf("bounds" to bounds) + attrs).toMutableMap(), children = children)

    // iOS, run 47482839347: the card sat under the tab bar, and the tab is the smaller element at the point.
    private val ios = n("[0,0][375,812]", children = listOf(
        n("[16,717][359,791]", "resource-id" to "office-client-1", "accessibilityText" to "Test Client, HR9 7LT"),
        n("[150,727][225,778]", "resource-id" to "tab-clients", "accessibilityText" to "Clients, tab, 3 of 12"),
        n("[0,100][375,140]", "text" to "Clients   list"),
        n("[0,0][0,0]", "text" to "hidden"),
    ))

    @Test
    fun `the element at the tap point is the smallest labelled one containing it`() {
        assertThat(LandingScreen.atPoint(ios, Point(187, 754))).isEqualTo("tab-clients")
        assertThat(LandingScreen.atPoint(ios, Point(187, 720))).isEqualTo("office-client-1")
        assertThat(LandingScreen.atPoint(ios, Point(5, 5))).isNull()
    }

    @Test
    fun `labels are in reading order, ids before words, whitespace collapsed, empty bounds skipped`() {
        assertThat(LandingScreen.shows(ios)).isEqualTo("[\"Clients list\", office-client-1, tab-clients]")
    }

    @Test
    fun `a long screen is cut after eight labels`() {
        val many = n("[0,0][10,1000]", children = (0 until 10).map { n("[0,${it * 10}][10,${it * 10 + 5}]", "resource-id" to "r$it") })
        assertThat(LandingScreen.shows(many)).isEqualTo("[r0, r1, r2, r3, r4, r5, r6, r7, …]")
    }
}
