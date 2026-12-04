package maestro.drivers

import com.google.common.truth.Truth.assertThat
import device.IOSDevice
import io.mockk.every
import io.mockk.mockk
import maestro.Filters
import maestro.Maestro
import maestro.OnDeviceElementQuery
import maestro.nearside.NearSideSelector
import org.junit.jupiter.api.Test
import xcuitest.api.NearSideElement
import xcuitest.api.NearSideFindResponse
import xcuitest.api.NearSideWaitUntilRequest
import xcuitest.api.NearSideWaitUntilResponse

/** The runner's HTTP server kills a request at 100 s, so a longer wait is asked in several. */
class IOSLongWaitTest {

    private val found = NearSideWaitUntilResponse(ok = true)
    private val missing = NearSideWaitUntilResponse(ok = false)

    /** Runs a wait against a runner that takes the whole slice, on a fake clock. */
    private fun wait(timeoutMs: Long, pollOverrunMs: Long = 0, foundAtMs: Long = Long.MAX_VALUE): Triple<List<Long>, Long, Boolean> {
        var clock = 0L
        val slices = mutableListOf<Long>()
        val response = IOSDriver.waitInSlices(timeoutMs, nowMs = { clock }) { slice ->
            slices += slice
            if (foundAtMs <= clock + slice) {
                clock = maxOf(clock, foundAtMs)
                found
            } else {
                clock += slice + pollOverrunMs
                missing
            }
        }
        assertThat(response.elapsedMs).isEqualTo(clock)
        assertThat(response.requests).isEqualTo(slices.size)
        return Triple(slices, clock, response.last.ok)
    }

    @Test
    fun `a 120 s wait on something missing ends at 120 s, and no request reaches the server's 100 s`() {
        assertThat(wait(120_000)).isEqualTo(Triple(listOf(60_000L, 60_000L), 120_000L, false))
    }

    @Test
    fun `a wait that fits in one request is sent unchanged`() {
        assertThat(wait(17_000).first).containsExactly(17_000L)
        assertThat(wait(60_000).first).containsExactly(60_000L)
        assertThat(wait(0).first).containsExactly(0L)
    }

    @Test
    fun `an element that appears in a later request ends the wait there`() {
        assertThat(wait(120_000, foundAtMs = 110_000)).isEqualTo(Triple(listOf(60_000L, 60_000L), 110_000L, true))
        assertThat(wait(120_000, foundAtMs = 5_000)).isEqualTo(Triple(listOf(60_000L), 5_000L, true))
    }

    @Test
    fun `a slow poll is taken off what is left, never added to the wait`() {
        assertThat(wait(120_000, pollOverrunMs = 4_000).first).containsExactly(60_000L, 56_000L).inOrder()
    }

    @Test
    fun `a runner that answers a little early is asked once more for what is left`() {
        assertThat(wait(120_000, pollOverrunMs = -200)).isEqualTo(Triple(listOf(60_000L, 60_000L, 400L), 119_800L, false))
    }

    private val selector = NearSideSelector(idRegex = "late")

    @Test
    fun `the driver asks the device in slices, and a missing element is an ordinary not-found`() {
        val sent = mutableListOf<NearSideWaitUntilRequest>()
        val device = mockk<IOSDevice>(relaxed = true) {
            // answers at once: the driver's own clock barely moves, so the test needs no 2-minute sleep
            every { nearSideWaitUntil(capture(sent)) } answers { if (sent.size < 3) missing else found.copy(last = NearSideFindResponse(matches = listOf(NearSideElement(mapOf("resource-id" to "late", "bounds" to "[0,0][10,10]"))))) }
        }

        val matches = IOSDriver(device).queryOnDeviceElements(OnDeviceElementQuery.NearSide(selector, 120_000))

        assertThat(matches).hasSize(1)
        assertThat(sent.map { it.timeoutMs }.max()).isEqualTo(60_000L)
        assertThat(sent).hasSize(3)
    }

    @Test
    fun `a missing element over a short wait is null, so the assertion fails with its evidence`() {
        val device = mockk<IOSDevice>(relaxed = true) { every { nearSideWaitUntil(any()) } returns missing }
        val driver = IOSDriver(device)

        val result = Maestro(driver).findElementWithTimeout(1_000, Filters.idMatches("late".toRegex()), nearSide = selector)

        assertThat(result).isNull()
    }
}
