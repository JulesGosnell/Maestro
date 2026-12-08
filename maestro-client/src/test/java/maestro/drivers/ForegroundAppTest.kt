package maestro.drivers

import com.google.common.truth.Truth.assertThat
import dadb.AdbShellResponse
import dadb.Dadb
import device.IOSDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import maestro.ForegroundInfo
import org.junit.jupiter.api.Test
import java.net.ServerSocket

/** norn#514: the drivers' failure-path foreground read. */
class ForegroundAppTest {

    private val googleOnTop = """
        |  mResumedActivity: ActivityRecord{1a2b3c u0 com.google.android.googlequicksearchbox/com.google.android.apps.search.googleapp.searchbox.SearchboxActivity t42}
        |  mCurrentFocus=Window{4d5e6f u0 com.google.android.googlequicksearchbox/com.google.android.apps.search.googleapp.searchbox.SearchboxActivity}
    """.trimMargin()

    @Test
    fun `android - ONE shell round trip names the resumed activity and the focused window`() {
        val dadb = mockk<Dadb>(relaxed = true)
        every { dadb.shell(any()) } returns AdbShellResponse(googleOnTop, "", 0)
        val driver = AndroidDriver(dadb, hostPort = ServerSocket(0).use { it.localPort })

        val info = driver.foregroundApp()

        assertThat(info).isEqualTo(
            ForegroundInfo(
                packageName = "com.google.android.googlequicksearchbox",
                activity = "com.google.android.apps.search.googleapp.searchbox.SearchboxActivity",
                focus = "com.google.android.googlequicksearchbox/com.google.android.apps.search.googleapp.searchbox.SearchboxActivity",
            )
        )
        verify(exactly = 1) { dadb.shell(any()) }
        verify(exactly = 1) { dadb.shell(AndroidDriver.FOREGROUND_COMMAND) }
    }

    @Test
    fun `android - newer topResumedActivity form, a short activity name and a system window in focus`() {
        val info = AndroidDriver.parseForeground(
            """
            |  topResumedActivity=ActivityRecord{77 u0 com.example.app/.MainActivity t9}
            |  mCurrentFocus=Window{88 u0 NotificationShade}
            """.trimMargin()
        )
        assertThat(info).isEqualTo(ForegroundInfo("com.example.app", "com.example.app.MainActivity", "NotificationShade"))
    }

    @Test
    fun `android - nothing matched is an empty answer, not an error`() {
        assertThat(AndroidDriver.parseForeground("")).isEqualTo(ForegroundInfo(null, null, null))
    }

    @Test
    fun `ios - the bundle id from the runner's existing runningApp route`() {
        val device = mockk<IOSDevice>(relaxed = true)
        every { device.foregroundAppId() } returns "com.apple.springboard"
        assertThat(IOSDriver(device).foregroundApp()).isEqualTo(ForegroundInfo("com.apple.springboard"))
    }
}
