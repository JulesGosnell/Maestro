import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import xcuitest.installer.LocalXCTestInstaller

class RunnerLogTailTest {

    // The shape of the runner log artha run 46304576393 left when XCTest died at +65 s.
    private val deadRunnerLog = """
        2026-11-29 20:20:34.495 xcodebuild[44123] IDERunDestination: Supported platforms is empty.
        0000 maestro-driver-iosUITests-Runner[44749] [Default] Running tests...
        2026-11-29 20:20:46.171 maestro-driver-iosUITests-Runner[44749] snapshotKeyHonorModalViews configured to value: (null)
        2026-11-29 20:21:51.875 maestro-driver-iosUITests-Runner[44749] [Default] Failed to initialize for UI testing: Timed out waiting for AX loaded notification


        *** If you believe this error represents a bug, please attach the result bundle at /tmp/x.xcresult

    """.trimIndent()

    @Test
    fun `tail skips blank lines and keeps the cause above xcodebuild's trailer`() {
        val tail = LocalXCTestInstaller.runnerLogTail(deadRunnerLog, n = 2)

        assertThat(tail.lines()).hasSize(2)
        assertThat(tail).contains("Timed out waiting for AX loaded notification")
        assertThat(tail.lines().last()).startsWith("*** If you believe")
    }

    @Test
    fun `a short log is returned whole`() {
        assertThat(LocalXCTestInstaller.runnerLogTail("one\n\ntwo\n")).isEqualTo("one\ntwo")
    }

    @Test
    fun `an empty log gives an empty tail`() {
        assertThat(LocalXCTestInstaller.runnerLogTail("\n\n")).isEmpty()
    }
}
