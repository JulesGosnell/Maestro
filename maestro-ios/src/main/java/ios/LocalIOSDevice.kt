package ios

import com.github.michaelbull.result.*
import device.IOSDevice
import device.IOSScreenRecording
import xcuitest.api.DeviceInfo
import xcuitest.api.NearSideCapabilities
import xcuitest.api.NearSideWaitUntilRequest
import xcuitest.api.NearSideWaitUntilResponse
import ios.hosttouch.HostTouch
import ios.xctest.XCTestIOSDevice
import okio.Sink
import java.io.InputStream
import hierarchy.ViewHierarchy
import maestro.utils.Insight
import maestro.utils.Insights
import maestro.utils.NoopInsights
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LocalIOSDevice(
    override val deviceId: String?,
    private val xcTestDevice: XCTestIOSDevice,
    private val deviceController: IOSDevice,
    private val insights: Insights = NoopInsights,
    // smithr#1313: gestures through the simulator's built-in digitizer; null = XCTest, as before
    private val hostTouch: HostTouch? = null,
) : IOSDevice {

    private val executor by lazy { Executors.newSingleThreadScheduledExecutor() }

    override fun open() {
        xcTestDevice.open()
    }

    override fun deviceInfo(): DeviceInfo {
        return xcTestDevice.deviceInfo()
    }

    override fun foregroundAppId(): String? = xcTestDevice.foregroundAppId()

    override fun nearSideCapabilities(): NearSideCapabilities? {
        return xcTestDevice.nearSideCapabilities()
    }

    override fun nearSideWaitUntil(request: NearSideWaitUntilRequest): NearSideWaitUntilResponse {
        return xcTestDevice.nearSideWaitUntil(request)
    }

    override fun screenStatic(timeoutMs: Long): xcuitest.api.ScreenStaticResponse {
        return xcTestDevice.screenStatic(timeoutMs)
    }

    override fun viewHierarchy(excludeKeyboardElements: Boolean): ViewHierarchy {
        var isViewHierarchyInProgress = true
        val future = executor.schedule(
            {
                if (isViewHierarchyInProgress) {
                    insights.report(
                        Insight(
                            message = "Retrieving the hierarchy is taking longer than usual. This might be due to a " +
                                    "deep hierarchy in the current view. Please wait a bit more to complete the operation.",
                            level = Insight.Level.WARNING,
                        )
                    )
                }
            }, 15, TimeUnit.SECONDS
        )
        val result = xcTestDevice.viewHierarchy(excludeKeyboardElements)
        isViewHierarchyInProgress = false
        if (!future.isDone) {
            future.cancel(false)
        }
        return result
    }

    override fun tap(x: Int, y: Int) {
        val host = hostTouch ?: return HostTouch.xctest("tap ($x, $y)") { xcTestDevice.tap(x, y) }
        host.tap(x, y, HostTouch.TAP_HOLD_MS) { xcTestDevice.tap(x, y) }
    }

    override fun longPress(x: Int, y: Int, durationMs: Long) {
        val host = hostTouch ?: return HostTouch.xctest("longPress ($x, $y) hold=${durationMs}ms") {
            xcTestDevice.longPress(x, y, durationMs)
        }
        host.tap(x, y, durationMs) { xcTestDevice.longPress(x, y, durationMs) }
    }

    override fun pressKey(name: String) {
        xcTestDevice.pressKey(name)
    }

    override fun pressButton(name: String) {
        xcTestDevice.pressButton(name)
    }

    override fun scroll(
        xStart: Double,
        yStart: Double,
        xEnd: Double,
        yEnd: Double,
        duration: Double
    ) {
        val host = hostTouch ?: return HostTouch.xctest(
            "swipe (${xStart.toInt()}, ${yStart.toInt()})->(${xEnd.toInt()}, ${yEnd.toInt()}) move=${(duration * 1000).toLong()}ms"
        ) { xcTestDevice.scrollV2(xStart, yStart, xEnd, yEnd, duration) }
        host.swipe(xStart, yStart, xEnd, yEnd, (duration * 1000).toLong()) {
            xcTestDevice.scrollV2(xStart, yStart, xEnd, yEnd, duration)
        }
    }

    override fun input(text: String) {
        xcTestDevice.input(text)
    }

    override fun install(stream: InputStream) {
        deviceController.install(stream)
    }

    override fun uninstall(id: String) {
        deviceController.uninstall(id)
    }

    override fun clearAppState(id: String) {
        deviceController.clearAppState(id)
    }

    override fun clearKeychain(): Result<Unit, Throwable> {
        return deviceController.clearKeychain()
    }

    override fun launch(
        id: String,
        launchArguments: Map<String, Any>,
    ) {
        try {
            deviceController.launch(id, launchArguments)
        } catch (e: UnsupportedOperationException) {
            // devicectl cannot launch an app on a physical device; the XCTest runner can
            xcTestDevice.launch(id, launchArguments)
        } catch (e: IllegalStateException) {
            // a controller that reports it cannot launch falls back the same way
            xcTestDevice.launch(id, launchArguments)
        }
    }

    override fun stop(id: String) {
        xcTestDevice.stop(id)
    }

    override fun isKeyboardVisible(): Boolean {
        return xcTestDevice.isKeyboardVisible()
    }

    override fun openLink(link: String): Result<Unit, Throwable> {
        return deviceController.openLink(link)
    }

    override fun takeScreenshot(out: Sink, compressed: Boolean) {
        xcTestDevice.takeScreenshot(out, compressed)
    }

    override fun startScreenRecording(out: Sink): IOSScreenRecording {
        return deviceController.startScreenRecording(out)
    }

    override fun setLocation(latitude: Double, longitude: Double): Result<Unit, Throwable> {
        return deviceController.setLocation(latitude, longitude)
    }

    override fun setOrientation(orientation: String) {
        xcTestDevice.setOrientation(orientation)
        hostTouch?.orientationChanged(orientation)
    }

    override fun isShutdown(): Boolean {
        return xcTestDevice.isShutdown()
    }

    override fun close() {
        hostTouch?.close()
        xcTestDevice.close()
    }

    override fun isScreenStatic(): Boolean {
        return xcTestDevice.isScreenStatic()
    }

    override fun setPermissions(id: String, permissions: Map<String, String>) {
        deviceController.setPermissions(id, permissions)
        xcTestDevice.setPermissions(id, permissions)
    }

    override fun eraseText(charactersToErase: Int) {
        xcTestDevice.eraseText(charactersToErase)
    }

    override fun addMedia(path: String) {
        deviceController.addMedia(path)
    }
}
