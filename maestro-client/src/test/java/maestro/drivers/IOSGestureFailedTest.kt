package maestro.drivers

import com.google.common.truth.Truth.assertThat
import device.IOSDevice
import io.mockk.every
import io.mockk.mockk
import ios.IOSDeviceErrors
import maestro.MaestroException
import maestro.Point
import org.junit.jupiter.api.Test

/** norn#525: a host gesture that failed after sending fails the step; it never reports COMPLETED. */
class IOSGestureFailedTest {

    @Test
    fun `a failed tap is a MaestroException that names the gesture`() {
        val device = mockk<IOSDevice>(relaxed = true)
        every { device.tap(any(), any()) } throws IOSDeviceErrors.GestureFailed("no answer within 10100ms")
        val e = runCatching { IOSDriver(device).tap(Point(195, 422)) }.exceptionOrNull()
        assertThat(e).isInstanceOf(MaestroException.GestureFailed::class.java)
        assertThat(e!!.message).contains("tap failed: no answer within 10100ms")
    }
}
