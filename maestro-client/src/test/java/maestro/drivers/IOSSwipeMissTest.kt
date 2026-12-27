package maestro.drivers

import com.google.common.truth.Truth.assertThat
import device.IOSDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import maestro.Point
import maestro.utils.network.XCUITestServerError
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The scroll loop (Orchestra.scrollUntilVisibleProgressBounded) makes a swipe again when the swipe call itself
 * ends on a miss. That is safe only while such a miss can come from nothing but the settle wait BEFORE the
 * gesture: pinned here, on the real driver.
 */
class IOSSwipeMissTest {

    private val miss = XCUITestServerError.TransientIssue("viewHierarchy", "XCTest recorded an issue during /viewHierarchy")

    @Test
    fun `a swipe that ends on a miss has not moved the finger`() {
        val device = mockk<IOSDevice>(relaxed = true) {
            // about as slow as a real answer: an instant one is polled, and recorded, until the memory is full
            every { isScreenStatic() } answers { Thread.sleep(50); false }
            every { viewHierarchy(any()) } throws miss
        }

        val thrown = assertThrows<XCUITestServerError.TransientIssue> {
            IOSDriver(device).swipe(Point(10, 10), Point(10, 5), 100)
        }

        assertThat(thrown).isEqualTo(miss)
        verify(exactly = 0) { device.scroll(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `after the gesture the swipe call reads nothing more`() {
        val order = mutableListOf<String>()
        val device = mockk<IOSDevice>(relaxed = true) {
            every { isScreenStatic() } answers { order += "static"; true }
            every { viewHierarchy(any()) } answers { order += "hierarchy"; throw miss }
            every { scroll(any(), any(), any(), any(), any()) } answers { order += "gesture" }
        }

        IOSDriver(device).swipe(Point(10, 10), Point(10, 5), 100)

        assertThat(order).containsExactly("static", "gesture").inOrder()
    }
}
