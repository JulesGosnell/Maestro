package maestro.orchestra

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import maestro.DeviceInfo
import maestro.Driver
import maestro.ForegroundInfo
import maestro.Maestro
import maestro.MaestroException
import maestro.ScrollDirection
import maestro.TreeNode
import maestro.ViewHierarchy
import maestro.device.Platform
import maestro.js.RhinoJsEngine
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch

/** norn#514: a failed wait names who owns the screen; a passing one asks nothing. */
class ForegroundOnFailureTest {

    private val appId = "com.artha.app"
    private val google = ForegroundInfo(
        packageName = "com.google.android.googlequicksearchbox",
        activity = "com.google.android.googlequicksearchbox.SearchActivity",
        focus = "com.google.android.googlequicksearchbox/com.google.android.googlequicksearchbox.SearchActivity",
    )

    /** Counts foreground reads; [answer] decides each one. */
    private class Phone(val mock: Driver, val root: TreeNode, val answer: () -> ForegroundInfo?) : Driver by mock {
        var foregroundReads = 0
        override fun deviceInfo() = DeviceInfo(Platform.ANDROID, 390, 844, 390, 844)
        override fun capabilities() = emptyList<maestro.Capability>()
        override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode = root
        override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? = null
        override fun foregroundApp(): ForegroundInfo? { foregroundReads++; return answer() }
    }

    private fun node(id: String) = TreeNode(
        attributes = mutableMapOf("resource-id" to id, "bounds" to "[0,100][100,150]", "enabled" to "true"),
        enabled = true,
    )

    private val screen = TreeNode(attributes = mutableMapOf("bounds" to "[0,0][390,844]"), children = listOf(node("home")))

    private fun phone(answer: () -> ForegroundInfo? = { google }) = Phone(mockk(relaxed = true), screen, answer)

    private val missing = ElementSelector(idRegex = "tab-clients")
    private val present = ElementSelector(idRegex = "home")

    /** The failure's message, or null when the flow passed. */
    private fun run(phone: Phone, command: Command, timeoutMs: Long = 5_000L): String? {
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(phone),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
            foregroundReadTimeoutMs = timeoutMs,
        )
        val flow = listOf(MaestroCommand(ApplyConfigurationCommand(MaestroConfig(appId = appId))), MaestroCommand(command))
        val passed = runBlocking { orchestra.runFlow(flow) }
        assertThat(passed).isEqualTo(failure == null)
        failure?.let { assertThat(it).isInstanceOf(MaestroException.AssertionFailure::class.java) }
        return failure?.message
    }

    private val field = "foreground=com.google.android.googlequicksearchbox/com.google.android.googlequicksearchbox.SearchActivity " +
        "focus=com.google.android.googlequicksearchbox/com.google.android.googlequicksearchbox.SearchActivity"
    private val mismatch = "foreground is com.google.android.googlequicksearchbox, not the app under test com.artha.app"

    @Test
    fun `assertVisible failure names the foreign foreground and says it is not the app under test`() {
        val phone = phone()
        val message = run(phone, AssertConditionCommand(Condition(visible = missing)))!!
        assertThat(message).startsWith("Assertion is false: ")
        assertThat(message).endsWith(" | $field; $mismatch")
        assertThat(phone.foregroundReads).isEqualTo(1)
    }

    @Test
    fun `assertNotVisible failure carries the field`() {
        val phone = phone()
        assertThat(run(phone, AssertConditionCommand(Condition(notVisible = present)))).endsWith(" | $field; $mismatch")
    }

    @Test
    fun `tapWhenReady failure carries the field`() {
        val phone = phone()
        assertThat(run(phone, TapWhenReadyCommand(selector = missing, timeout = "300"))).endsWith(" | $field; $mismatch")
        assertThat(phone.foregroundReads).isEqualTo(1)
    }

    @Test
    fun `scrollUntilVisible failure keeps ElementNotFound and carries the field`() {
        val phone = phone()
        var failure: Throwable? = null
        val orchestra = Orchestra(
            Maestro(phone),
            lookupTimeoutMs = 300L,
            optionalLookupTimeoutMs = 300L,
            jsEngineFactory = { RhinoJsEngine(platform = "android") },
            onCommandFailed = { _, _, e -> failure = e; Orchestra.ErrorResolution.FAIL },
        )
        val scroll = ScrollUntilVisibleCommand(
            selector = missing, direction = ScrollDirection.DOWN, visibilityPercentage = 100, timeout = "500", centerElement = false,
        )
        runBlocking { orchestra.runFlow(listOf(MaestroCommand(ApplyConfigurationCommand(MaestroConfig(appId = appId))), MaestroCommand(scroll))) }
        assertThat(failure).isInstanceOf(MaestroException.ElementNotFound::class.java)
        assertThat(failure!!.message).endsWith(" | $field; $mismatch")
    }

    @Test
    fun `the app under test in the foreground - the field without the mismatch sentence`() {
        val phone = phone { ForegroundInfo(appId, "$appId.MainActivity", "$appId/$appId.MainActivity") }
        assertThat(run(phone, AssertConditionCommand(Condition(visible = missing))))
            .endsWith(" | foreground=$appId/$appId.MainActivity focus=$appId/$appId.MainActivity")
    }

    @Test
    fun `a read that never answers is bounded - UNKNOWN(timeout), never omitted`() {
        val never = CountDownLatch(1)
        try {
            val phone = phone { never.await(); google }
            assertThat(run(phone, AssertConditionCommand(Condition(visible = missing)), timeoutMs = 200L))
                .endsWith(" | foreground=UNKNOWN(timeout 200ms)")
        } finally {
            never.countDown()
        }
    }

    @Test
    fun `a timed-out read is interrupted, not left holding its thread`() {
        val never = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        try {
            val phone = phone {
                try { never.await() } catch (e: InterruptedException) { interrupted.countDown(); throw e }
                google
            }
            assertThat(run(phone, AssertConditionCommand(Condition(visible = missing)), timeoutMs = 200L))
                .endsWith(" | foreground=UNKNOWN(timeout 200ms)")
            assertThat(interrupted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
        } finally {
            never.countDown()
        }
    }

    @Test
    fun `a read that errors - UNKNOWN(error)`() {
        val phone = phone { throw IOException("adb: device offline") }
        assertThat(run(phone, AssertConditionCommand(Condition(visible = missing))))
            .endsWith(" | foreground=UNKNOWN(error: IOException: adb: device offline)")
    }

    @Test
    fun `a driver that does not expose it - UNKNOWN(not exposed)`() {
        val phone = phone { null }
        assertThat(run(phone, AssertConditionCommand(Condition(visible = missing))))
            .endsWith(" | foreground=UNKNOWN(android: not exposed)")
    }

    @Test
    fun `green path - passing waits make NO foreground call`() {
        val phone = phone()
        assertThat(run(phone, AssertConditionCommand(Condition(visible = present)))).isNull()
        assertThat(run(phone, AssertConditionCommand(Condition(notVisible = missing)))).isNull()
        assertThat(run(phone, TapWhenReadyCommand(selector = present, timeout = "300"))).isNull()
        assertThat(run(phone, ScrollUntilVisibleCommand(
            selector = present, direction = ScrollDirection.DOWN, visibilityPercentage = 100, timeout = "500", centerElement = false,
        ))).isNull()
        assertThat(phone.foregroundReads).isEqualTo(0)
    }
}
