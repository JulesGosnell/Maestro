/*
 *
 *  Copyright (c) 2022 mobile.dev inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *
 */

package maestro.orchestra

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import maestro.Bounds
import maestro.Driver
import maestro.ElementFilter
import maestro.ScrollEnd
import maestro.Filters
import com.github.romankh3.image.comparison.ImageComparison
import com.github.romankh3.image.comparison.model.ImageComparisonState
import io.grpc.Status
import maestro.*
import maestro.device.Platform
import maestro.Filters.asFilter
import maestro.FindElementResult
import maestro.Maestro
import maestro.MaestroException
import maestro.Point
import maestro.ScreenRecording
import maestro.UiElement
import maestro.UiElement.Companion.toUiElementOrNull
import maestro.ViewHierarchy
import maestro.ai.cloud.Defect
import maestro.ai.CloudAIPredictionEngine
import maestro.ai.AIPredictionEngine
import maestro.js.GraalJsEngine
import maestro.js.JsEngine
import maestro.js.RhinoJsEngine
import maestro.orchestra.error.UnicodeNotSupportedError
import maestro.orchestra.filter.FilterWithDescription
import maestro.orchestra.filter.TraitFilters
import maestro.orchestra.geo.Traveller
import maestro.orchestra.util.calculateElementRelativePoint
import maestro.orchestra.util.Env.evaluateScripts
import maestro.orchestra.yaml.YamlCommandReader
import maestro.toSwipeDirection
import maestro.SwipeDirection
import kotlin.system.measureTimeMillis
import maestro.utils.Insight
import maestro.utils.Insights
import maestro.utils.MaestroTimer
import maestro.utils.NoopInsights
import maestro.utils.StringUtils.toRegexSafe
import okhttp3.OkHttpClient
import okio.Buffer
import okio.BufferedSink
import okio.Sink
import okio.buffer
import okio.sink
import org.slf4j.LoggerFactory
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.lang.Long.max
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.Paths
import java.util.logging.Filter
import kotlin.coroutines.coroutineContext
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO

// TODO(bartkepacia): Use this in onCommandGeneratedOutput.
//  Caveat:
//    Large files should not be held in memory, instead they should be directly written to a Buffer
//    that is streamed to disk.
//  Idea:
//    Orchestra should expose a callback like "onResourceRequested: (Command, CommandOutputType)"

interface FlowController {
    suspend fun waitIfPaused()
    fun pause()
    fun resume()
    val isPaused: Boolean
}

class DefaultFlowController : FlowController {
    private var _isPaused = false

    override suspend fun waitIfPaused() {
        while (_isPaused) {
            if (!currentCoroutineContext().isActive) {
                break
            }
            Thread.sleep(500)
        }
    }

    override fun pause() {
        _isPaused = true
    }

    override fun resume() {
        _isPaused = false
    }

    override val isPaused: Boolean get() = _isPaused
}

/**
 * Orchestra translates high-level Maestro commands into method calls on the [Maestro] object.
 * It's the glue between the CLI and platform-specific [Driver]s (encapsulated in the [Maestro] object).
 * It's one of the core classes in this codebase.
 *
 * Orchestra should not know about:
 *  - Specific platforms where tests can be executed, such as Android, iOS, or the web.
 *  - File systems. It should instead write to [Sink]s that it requests from the caller.
 */
class Orchestra(
    private val maestro: Maestro,
    private val screenshotsDir: Path? = null, // TODO(bartekpacia): Orchestra shouldn't interact with files directly.
    private val lookupTimeoutMs: Long = 17000L,
    private val optionalLookupTimeoutMs: Long = 7000L,
    private val httpClient: OkHttpClient? = null,
    private val insights: Insights = NoopInsights,
    private val onFlowStart: (List<MaestroCommand>) -> Unit = {},
    private val onCommandStart: (Int, MaestroCommand) -> Unit = { _, _ -> },
    private val onCommandComplete: (Int, MaestroCommand) -> Unit = { _, _ -> },
    private val onCommandFailed: (Int, MaestroCommand, Throwable) -> ErrorResolution = { _, _, e -> throw e },
    private val onCommandWarned: (Int, MaestroCommand) -> Unit = { _, _ -> },
    private val onCommandSkipped: (Int, MaestroCommand) -> Unit = { _, _ -> },
    private val onCommandReset: (MaestroCommand) -> Unit = {},
    private val onCommandMetadataUpdate: (MaestroCommand, CommandMetadata) -> Unit = { _, _ -> },
    private val onCommandGeneratedOutput: (command: Command, defects: List<Defect>, screenshot: Buffer) -> Unit = { _, _, _ -> },
    private val apiKey: String? = null,
    private val AIPredictionEngine: AIPredictionEngine? = apiKey?.let { CloudAIPredictionEngine(it) },
    private val flowController: FlowController = DefaultFlowController(),
    internal val jsEngineFactory: (MaestroConfig?) -> JsEngine = { config ->
        val isRhino = config?.ext?.get("jsEngine") == "rhino"
        val platform = maestro.cachedDeviceInfo.platform.toString().lowercase()
        if (isRhino) {
            httpClient?.let { RhinoJsEngine(it, platform) } ?: RhinoJsEngine(platform = platform)
        } else {
            httpClient?.let { GraalJsEngine(it, platform) } ?: GraalJsEngine(platform = platform)
        }
    },
    // norn#514: bound on the failure-path foreground read
    private val foregroundReadTimeoutMs: Long = 5_000L,
) {

    private lateinit var jsEngine: JsEngine

    private var copiedText: String? = null

    private var timeMsOfLastInteraction = System.currentTimeMillis()

    private var screenRecording: ScreenRecording? = null

    private val rawCommandToMetadata = mutableMapOf<MaestroCommand, CommandMetadata>()

    suspend fun runFlow(commands: List<MaestroCommand>): Boolean {
        timeMsOfLastInteraction = System.currentTimeMillis()

        val config = YamlCommandReader.getConfig(commands)

        initJsEngine(config)
        initAndroidChromeDevTools(config)

        onFlowStart(commands)

        maestro.settleStats.reset()
        maestro.failurePrestate.clear()

        executeDefineVariablesCommands(commands, config)
        // filter out DefineVariablesCommand to not execute it twice
        val filteredCommands = commands.filter { it.asCommand() !is DefineVariablesCommand }

        var flowSuccess = false
        var exception: Throwable? = null
        try {
            val onStartSuccess = config?.onFlowStart?.commands?.let {
                executeCommands(
                    commands = it,
                    config = config,
                    shouldReinitJsEngine = false,
                )
            } ?: true

            if (onStartSuccess) {
                flowSuccess = executeCommands(
                    commands = filteredCommands,
                    config = config,
                    shouldReinitJsEngine = false,
                ).also {
                    // close existing screen recording, if left open.
                    screenRecording?.close()
                }
            }
        } catch (e: Throwable) {
            exception = e
        } finally {
            val onCompleteSuccess = config?.onFlowComplete?.commands?.let {
                executeCommands(
                    commands = it,
                    config = config,
                    shouldReinitJsEngine = false,
                )
            } ?: true

            jsEngine.close()

            // smithr#1246: one stdout line per flow (maestro.log capture is not reliable in CI)
            maestro.settleStats.emitFlowSummary(config?.name)
            // norn#486: a failure has already taken its snapshot (onCommandFailed); keep nothing
            maestro.failurePrestate.clear()

            exception?.let { throw it }

            return onCompleteSuccess && flowSuccess
        }
    }

    private suspend fun executeCommands(
        commands: List<MaestroCommand>,
        config: MaestroConfig? = null,
        shouldReinitJsEngine: Boolean = true,
    ): Boolean {
        if (shouldReinitJsEngine) {
            initJsEngine(config)
        }

        if (!currentCoroutineContext().isActive) {
            logger.info("Flow cancelled, skipping initAndroidChromeDevTools...")
        } else {
            initAndroidChromeDevTools(config)
        }

        commands
            .forEachIndexed { index, command ->
                if (!currentCoroutineContext().isActive) {
                    logger.info("[Command execution] Command skipped due to cancellation: $command")
                    onCommandSkipped(index, command)
                    return@forEachIndexed
                }

                // Check for pause before executing each command
                flowController.waitIfPaused()

                onCommandStart(index, command)

                jsEngine.onLogMessage { msg ->
                    val metadata = getMetadata(command)
                    updateMetadata(
                        command,
                        metadata.copy(logMessages = metadata.logMessages + msg)
                    )
                    logger.info("JsConsole: $msg")
                }

                val evaluatedCommand = command.evaluateScripts(jsEngine)
                val metadata = getMetadata(command)
                    .copy(
                        evaluatedCommand = evaluatedCommand,
                    )
                updateMetadata(command, metadata)

                val callback: (Insight) -> Unit = { insight ->
                    updateMetadata(
                        command,
                        getMetadata(command).copy(
                            insight = insight
                        )
                    )
                }
                insights.onInsightsUpdated(callback)

                try {
                    try {
                        executeCommand(evaluatedCommand, config)
                        onCommandComplete(index, command)
                    } catch (e: MaestroException) {
                        val isOptional =
                            command.asCommand()?.optional == true || command.elementSelector()?.optional == true
                        if (isOptional) throw CommandWarned(e.message)
                        else throw e
                    }
                } catch (ignored: CommandWarned) {
                    logger.info("[Command execution] CommandWarned: ${ignored.message}")
                    // Swallow exception, but add a warning as an insight
                    insights.report(Insight(message = ignored.message, level = Insight.Level.WARNING))
                    onCommandWarned(index, command)
                } catch (ignored: CommandSkipped) {
                    logger.info("[Command execution] CommandSkipped: ${ignored.message}")
                    // Swallow exception
                    onCommandSkipped(index, command)
                } catch (e: Throwable) {
                    logger.error("[Command execution] CommandFailed: ${e.message}")
                    val errorResolution = onCommandFailed(index, command, e)
                    when (errorResolution) {
                        ErrorResolution.FAIL -> return false
                        ErrorResolution.CONTINUE -> {} // Do nothing
                    }
                } finally {
                    insights.unregisterListener(callback)
                }
            }
        return true
    }

    @Synchronized
    private fun initJsEngine(config: MaestroConfig?) {
        if (this::jsEngine.isInitialized) {
            jsEngine.close()
        }
        jsEngine = jsEngineFactory(config)
    }

    private fun initAndroidChromeDevTools(config: MaestroConfig?) {
        if (config == null) return
        val shouldEnableAndroidChromeDevTools = config.ext["androidWebViewHierarchy"] == "devtools"
        maestro.setAndroidChromeDevToolsEnabled(shouldEnableAndroidChromeDevTools)
    }

    /**
     * Returns true if the command mutated device state (i.e. interacted with the device), false otherwise.
     */
    private suspend fun executeCommand(maestroCommand: MaestroCommand, config: MaestroConfig?): Boolean {
        // smithr#1246: one SETTLE-STATS line per command (settle / find / other); measure only.
        val type = maestroCommand.asCommand()?.let { it::class.simpleName } ?: "Unknown"
        val handle = maestro.settleStats.beginCommand(type)
        // norn#486: what the samples kept for a failure served; a scroll or assert's first
        // search read is its start state
        val command = maestroCommand.asCommand()
        val prestate = maestro.failurePrestate.beginCommand(
            command = command?.description(),
            selector = maestroCommand.elementSelector()?.description(),
            search = command is ScrollUntilVisibleCommand || command is AssertConditionCommand || command is AssertCommand,
        )
        try {
            return executeCommandUnmeasured(maestroCommand, config)
        } finally {
            maestro.failurePrestate.endCommand(prestate)
            maestro.settleStats.endCommand(handle)
        }
    }

    private suspend fun executeCommandUnmeasured(maestroCommand: MaestroCommand, config: MaestroConfig?): Boolean {
        val command = maestroCommand.asCommand()

        if (!currentCoroutineContext().isActive) {
            throw CommandSkipped
        }

        flowController.waitIfPaused()

        return when (command) {
            is TapOnElementCommand -> {
                tapOnElement(
                    command = command,
                    retryIfNoChange = command.retryIfNoChange ?: false,
                    waitUntilVisible = command.waitUntilVisible ?: false,
                    config = config
                )
            }

            is TapWhenReadyCommand -> withForegroundOnFailure(config?.appId) { tapWhenReady(command, config?.appId) }
            is TapOnPointCommand -> tapOnPoint(command, command.retryIfNoChange ?: false)
            is TapOnPointV2Command -> tapOnPointV2Command(command)
            is BackPressCommand -> backPressCommand()
            is HideKeyboardCommand -> hideKeyboardCommand()
            is ScrollCommand -> scrollVerticalCommand()
            is CopyTextFromCommand -> copyTextFromCommand(command)
            is SetClipboardCommand -> setClipboardCommand(command)
            is ScrollUntilVisibleCommand -> withForegroundOnFailure(config?.appId) { scrollUntilVisible(command) }
            is PasteTextCommand -> pasteText()
            is SwipeCommand -> swipeCommand(command)
            is AssertCommand -> withForegroundOnFailure(config?.appId) { assertCommand(command) }
            is AssertScreenshotCommand -> assertScreenshotCommand(command)
            is AssertConditionCommand -> withForegroundOnFailure(config?.appId) { assertConditionCommand(command) }
            is AssertNoDefectsWithAICommand -> assertNoDefectsWithAICommand(command, maestroCommand)
            is AssertWithAICommand -> assertWithAICommand(command, maestroCommand)
            is ExtractTextWithAICommand -> extractTextWithAICommand(command, maestroCommand)
            is InputTextCommand -> inputTextCommand(command)
            is InputRandomCommand -> inputTextRandomCommand(command)
            is LaunchAppCommand -> launchAppCommand(command)
            is SetPermissionsCommand -> setPermissionsCommand(command)
            is OpenLinkCommand -> openLinkCommand(command, config)
            is PressKeyCommand -> pressKeyCommand(command)
            is EraseTextCommand -> eraseTextCommand(command)
            is TakeScreenshotCommand -> takeScreenshotCommand(command)
            is StopAppCommand -> stopAppCommand(command)
            is KillAppCommand -> killAppCommand(command)
            is ClearStateCommand -> clearAppStateCommand(command)
            is ClearKeychainCommand -> clearKeychainCommand()
            is RunFlowCommand -> runFlowCommand(command, config)
            is SetLocationCommand -> setLocationCommand(command)
            is SetOrientationCommand -> setOrientationCommand(command)
            is RepeatCommand -> repeatCommand(command, maestroCommand, config)
            is DefineVariablesCommand -> defineVariablesCommand(command)
            is RunScriptCommand -> runScriptCommand(command)
            is EvalScriptCommand -> evalScriptCommand(command)
            is ApplyConfigurationCommand -> false
            is WaitForAnimationToEndCommand -> waitForAnimationToEndCommand(command)
            is TravelCommand -> travelCommand(command)
            is StartRecordingCommand -> startRecordingCommand(command)
            is StopRecordingCommand -> stopRecordingCommand()
            is AddMediaCommand -> addMediaCommand(command.mediaPaths)
            is SetAirplaneModeCommand -> setAirplaneMode(command)
            is ToggleAirplaneModeCommand -> toggleAirplaneMode()
            is RetryCommand -> retryCommand(command, config)
            else -> true
        }.also { mutating ->
            if (mutating) {
                timeMsOfLastInteraction = System.currentTimeMillis()
            }
        }
    }

    private fun setAirplaneMode(command: SetAirplaneModeCommand): Boolean {
        when (command.value) {
            AirplaneValue.Enable -> maestro.setAirplaneModeState(true)
            AirplaneValue.Disable -> maestro.setAirplaneModeState(false)
        }

        return true
    }

    private fun toggleAirplaneMode(): Boolean {
        maestro.setAirplaneModeState(!maestro.isAirplaneModeEnabled())
        return true
    }

    private fun travelCommand(command: TravelCommand): Boolean {
        Traveller.travel(
            maestro = maestro,
            points = command.points,
            speedMPS = command.speedMPS ?: 4.0,
        )

        return true
    }

    private fun addMediaCommand(mediaPaths: List<String>): Boolean {
        maestro.addMedia(mediaPaths)
        return true
    }

    /**
     * norn#514: on FAILURE ONLY, name who owns the screen. The green path makes no extra device call.
     * The read is bounded; on timeout or error the field says UNKNOWN(...) and is never omitted.
     */
    private inline fun <T> withForegroundOnFailure(appId: String?, block: () -> T): T = try {
        block()
    } catch (e: MaestroException.AssertionFailure) {
        val message = "${e.message} | ${foregroundField(appId)}"
        val enriched = if (e is MaestroException.ElementNotFound) {
            MaestroException.ElementNotFound(message, e.hierarchyRoot, e.debugMessage, e.cause)
        } else {
            MaestroException.AssertionFailure(message, e.hierarchyRoot, e.debugMessage, e.cause)
        }
        enriched.stackTrace = e.stackTrace
        throw enriched
    }

    internal fun foregroundField(appId: String?): String {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "norn-514-foreground").apply { isDaemon = true } }
        val info = try {
            executor.submit(Callable { maestro.foregroundApp() }).let { future ->
                try {
                    future.get(foregroundReadTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    val bound = if (foregroundReadTimeoutMs % 1000 == 0L) "${foregroundReadTimeoutMs / 1000}s" else "${foregroundReadTimeoutMs}ms"
                    return "foreground=UNKNOWN(timeout $bound)"
                }
            }
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            val reason = listOfNotNull(cause.javaClass.simpleName, cause.message).joinToString(": ")
                .replace(Regex("\\s+"), " ").take(120)
            return "foreground=UNKNOWN(error: $reason)"
        } finally {
            executor.shutdownNow() // smithr: a stuck read must not keep its thread + adb stream
        }
        if (info == null) {
            val platform = runCatching { maestro.cachedDeviceInfo.platform.toString().lowercase() }.getOrDefault("driver")
            return "foreground=UNKNOWN($platform: not exposed)"
        }
        val pkg = info.packageName
        val activity = info.activity
        val owner = when {
            pkg == null -> "UNKNOWN(no resumed activity)"
            activity == null -> pkg
            else -> "$pkg/${activity.removePrefix("$pkg/")}"
        }
        val field = buildString {
            append("foreground=").append(owner)
            info.focus?.let { append(" focus=").append(it) }
        }
        return if (appId != null && pkg != null && pkg != appId) {
            "$field; foreground is $pkg, not the app under test $appId"
        } else field
    }

    private fun assertConditionCommand(command: AssertConditionCommand): Boolean {
        val timeout = (command.timeoutMs() ?: lookupTimeoutMs)
        val debugMessage = """
            Assertion '${command.condition.description()}' failed. Check the UI hierarchy in debug artifacts to verify the element state and properties.
            
            Possible causes:
            - Element selector may be incorrect - check if there are similar elements with slightly different names/properties.
            - Element may be temporarily unavailable due to loading state
            - This could be a real regression that needs to be addressed
        """.trimIndent()
        if (!evaluateCondition(command.condition, timeoutMs = timeout, commandOptional = command.optional)) {
            throw MaestroException.AssertionFailure(
                message = "Assertion is false: ${command.condition.description()}",
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = debugMessage
            )
        }

        return false
    }

    private suspend fun assertNoDefectsWithAICommand(
        command: AssertNoDefectsWithAICommand,
        maestroCommand: MaestroCommand
    ): Boolean {
        if (AIPredictionEngine == null) {
            throw MaestroException.CloudApiKeyNotAvailable("`MAESTRO_CLOUD_API_KEY` is not available. Did you export MAESTRO_CLOUD_API_KEY?")
        }

        val metadata = getMetadata(maestroCommand)

        val imageData = Buffer()
        maestro.takeScreenshot(imageData, compressed = false)

        val defects = AIPredictionEngine.findDefects(
            screen = imageData.copy().readByteArray(),
        )

        if (defects.isNotEmpty()) {
            onCommandGeneratedOutput(command, defects, imageData)

            val word = if (defects.size == 1) "defect" else "defects"
            val reasoning =
                "Found ${defects.size} possible $word:\n${defects.joinToString("\n") { "- ${it.reasoning}" }}"

            updateMetadata(maestroCommand, metadata.copy(aiReasoning = reasoning))


            throw MaestroException.AssertionFailure(
                message = """
                    |$reasoning
                    |
                    """.trimMargin(),
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = "AI-powered visual defect detection failed. Check the UI and screenshots in debug artifacts to verify if there are actual visual issues that were missed or if the AI detection needs adjustment."
            )
        }

        return false
    }

    private suspend fun assertWithAICommand(command: AssertWithAICommand, maestroCommand: MaestroCommand): Boolean {
        if (AIPredictionEngine == null) {
            throw MaestroException.CloudApiKeyNotAvailable("`MAESTRO_CLOUD_API_KEY` is not available. Did you export MAESTRO_CLOUD_API_KEY?")
        }

        val metadata = getMetadata(maestroCommand)

        val imageData = Buffer()
        maestro.takeScreenshot(imageData, compressed = false)
        val defect = AIPredictionEngine.performAssertion(
            screen = imageData.copy().readByteArray(),
            assertion = command.assertion,
        )

        if (defect != null) {
            onCommandGeneratedOutput(command, listOf(defect), imageData)

            val reasoning = "Assertion \"${command.assertion}\" failed:\n${defect.reasoning}"
            updateMetadata(maestroCommand, metadata.copy(aiReasoning = reasoning))

            throw MaestroException.AssertionFailure(
                message = """
                    |$reasoning
                    """.trimMargin(),
                hierarchyRoot = maestro.viewHierarchy().root,
            debugMessage = "AI-powered assertion failed. Check the UI and screenshots in debug artifacts to verify if there are actual visual issues that were missed or if the AI detection needs adjustment.")
        }

        return false
    }

    private suspend fun extractTextWithAICommand(
        command: ExtractTextWithAICommand,
        maestroCommand: MaestroCommand
    ): Boolean {
        if (AIPredictionEngine == null) {
            throw MaestroException.CloudApiKeyNotAvailable("`MAESTRO_CLOUD_API_KEY` is not available. Did you export MAESTRO_CLOUD_API_KEY?")
        }

        val metadata = getMetadata(maestroCommand)

        val imageData = Buffer()
        maestro.takeScreenshot(imageData, compressed = false)
        val text = AIPredictionEngine.extractText(
            screen = imageData.copy().readByteArray(),
            query = command.query,
        )

        updateMetadata(
            maestroCommand, metadata.copy(
                aiReasoning = "Query: \"${command.query}\"\nExtracted text: $text"
            )
        )
        jsEngine.putEnv(command.outputVariable, text)

        return false
    }

    private fun normalizeScreenshotPath(path: String): String {
        val imageExtensions = listOf(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".tiff", ".wbmp", ".heic", ".heif")
        return if (imageExtensions.any { path.endsWith(it, ignoreCase = true) }) path else "$path.png"
    }

    private fun assertScreenshotCommand(command: AssertScreenshotCommand): Boolean {
        val path = normalizeScreenshotPath(command.path)
        val thresholdDifferencePercentage = (100 - command.thresholdPercentage)

        val candidates = buildList {
            command.flowPath?.let { add(it.resolve(path).toFile()) }
            screenshotsDir?.let { add(it.resolve(path).toFile()) }
            add(File(path))
        }.distinctBy { it.canonicalPath }

        val expectedFile = candidates.firstOrNull { it.exists() }
            ?: throw MaestroException.AssertionFailure(
                message = "Screenshot file not found: $path. Searched in:\n" +
                    candidates.joinToString("\n") { "  - ${it.absolutePath}" },
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = "The assertScreenshot command requires a pre-existing reference screenshot. " +
                    "Create it at one of the searched locations above."
            )

        expectedFile.parentFile?.mkdirs()

        // Temp file is always PNG since maestro.takeScreenshot produces PNG
        val actualScreenshotFile = File
            .createTempFile("screenshot-${System.currentTimeMillis()}", ".png")
            .also { it.deleteOnExit() }

        val cropOn = command.cropOn
        if (cropOn != null) {
            val elementResult = findElement(cropOn, optional = command.optional)
            val bounds = elementResult.element.bounds
            if (bounds.width <= 0 || bounds.height <= 0) {
                throw MaestroException.AssertionFailure(
                    message = "Cannot crop screenshot: element '${cropOn.description()}' has invalid dimensions (width: ${bounds.width}, height: ${bounds.height}). The element must have positive width and height to crop the screenshot.",
                    hierarchyRoot = maestro.viewHierarchy().root,
                    debugMessage = "The assertScreenshot command with cropOn requires an element with positive dimensions. The found element has bounds: x=${bounds.x}, y=${bounds.y}, width=${bounds.width}, height=${bounds.height}."
                )
            }
            maestro.takeScreenshot(actualScreenshotFile.sink(), false, bounds)
        } else {
            maestro.takeScreenshot(actualScreenshotFile.sink(), false)
        }

        val actualImage: BufferedImage = ImageIO.read(actualScreenshotFile)

        val expectedImage: BufferedImage = ImageIO.read(expectedFile) ?: throw MaestroException.AssertionFailure(
            message = "Failed to read image file: ${expectedFile.absolutePath}. Unsupported image format or file could not be read.",
            hierarchyRoot = maestro.viewHierarchy().root,
            debugMessage = "The assertScreenshot command requires a valid image file. Supported formats include PNG, JPEG, GIF, BMP, TIFF, and WBMP. The file at ${expectedFile.absolutePath} could not be read."
        )

        val baseName = if (path.contains('.')) {
            path.substringBeforeLast('.')
        } else {
            path
        }
        val diffFileName = "${baseName}_diff.png"
        val diffFile = expectedFile.parentFile?.resolve(diffFileName) ?: File(diffFileName)

        val comparison =
            ImageComparison(expectedImage, actualImage, diffFile)

        comparison.apply {
            allowingPercentOfDifferentPixels = thresholdDifferencePercentage
            rectangleLineWidth = 10
            pixelToleranceLevel = 0.1 
            minimalRectangleSize = 40
        }

        val comparisonState = comparison.compareImages()

        when (comparisonState.imageComparisonState) {
            ImageComparisonState.MATCH -> return true
            ImageComparisonState.SIZE_MISMATCH -> throw MaestroException.AssertionFailure(
                message = "Screenshot size mismatch: ${command.description()} - expected ${expectedImage.width}x${expectedImage.height}, actual ${actualImage.width}x${actualImage.height}. Screenshots must have the same dimensions to compare.",
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = "The assertScreenshot command requires the actual screenshot to have the same dimensions as the reference. Expected: ${expectedImage.width}x${expectedImage.height}, got: ${actualImage.width}x${actualImage.height}. Use the same device/emulator or cropOn to align dimensions."
            )
            ImageComparisonState.MISMATCH -> throw MaestroException.AssertionFailure(
                message = "Comparison error: ${command.description()} - threshold not met, current: ${100 - comparisonState.differencePercent}%",
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = "Screenshot comparison failed. Check the diff image at ${diffFile.absolutePath} to see the differences. Adjust the thresholdPercentage if the differences are acceptable."
            )
            else -> throw MaestroException.AssertionFailure(
                message = "Screenshot comparison failed: ${command.description()} - unexpected comparison state ${comparisonState.imageComparisonState}.",
                hierarchyRoot = maestro.viewHierarchy().root,
                debugMessage = "The assertScreenshot command encountered an unexpected result from the image comparison. State: ${comparisonState.imageComparisonState}"
            )
        }
    }


    private fun evalScriptCommand(command: EvalScriptCommand): Boolean {
        command.scriptString.evaluateScripts(jsEngine)

        // We do not actually know if there were any mutations, but we assume there were
        return true
    }

    private fun runScriptCommand(command: RunScriptCommand): Boolean {
        return if (evaluateCondition(command.condition, commandOptional = command.optional)) {
            jsEngine.evaluateScript(
                script = command.script,
                env = command.env,
                sourceName = command.sourceDescription,
                runInSubScope = true,
            )

            // We do not actually know if there were any mutations, but we assume there were
            true
        } else {
            throw CommandSkipped
        }
    }

    private fun waitForAnimationToEndCommand(command: WaitForAnimationToEndCommand): Boolean {
        maestro.waitForAnimationToEnd(command.timeout)

        return true
    }

    private fun defineVariablesCommand(command: DefineVariablesCommand): Boolean {
        command.env.forEach { (name, value) ->
            jsEngine.putEnv(name, value)
        }

        return false
    }

    private fun setLocationCommand(command: SetLocationCommand): Boolean {
        maestro.setLocation(command.latitude, command.longitude)

        return true
    }

    private fun setOrientationCommand(command: SetOrientationCommand): Boolean {
        maestro.setOrientation(command.resolvedOrientation())

        return true
    }

    private fun clearAppStateCommand(command: ClearStateCommand): Boolean {
        maestro.clearAppState(command.appId)
        // Android's clear command also resets permissions
        // Reset all permissions to unset so both platforms behave the same
        maestro.setPermissions(command.appId, mapOf("all" to "unset"))

        return true
    }

    private fun stopAppCommand(command: StopAppCommand): Boolean {
        maestro.stopApp(command.appId)

        return true
    }

    private fun killAppCommand(command: KillAppCommand): Boolean {
        maestro.killApp(command.appId)

        return true
    }

    private fun scrollVerticalCommand(): Boolean {
        maestro.scrollVertical()
        return true
    }

    private fun scrollUntilVisible(command: ScrollUntilVisibleCommand): Boolean {
        if (command.progressBounded) return scrollUntilVisibleProgressBounded(command)
        val endTime = System.currentTimeMillis() + command.timeout.toLong()
        val direction = command.direction.toSwipeDirection()
        val deviceInfo = maestro.deviceInfo()

        var retryCenterCount = 0
        val maxRetryCenterCount = 4 // for when the list is no longer scrollable (last element) but the element is visible
        // norn#492: the target's bounds at the last not-centred check. Unchanged after a swipe means
        // nothing moved; ScrollEnd then decides, geometrically, whether that is a real end.
        var lastNotCentredBounds: Bounds? = null

        do {
            try {
                val element = findElement(command.selector, command.optional, 500).element
                val visibility = element.getVisiblePercentage(deviceInfo.widthGrid, deviceInfo.heightGrid)

                logger.info("Scrolling try count: $retryCenterCount, DeviceWidth: ${deviceInfo.widthGrid}, DeviceWidth: ${deviceInfo.heightGrid}")
                logger.info("Element bounds: ${element.bounds}")
                logger.info("Visibility Percent: $visibility")
                logger.info("Command centerElement: $command.centerElement")
                logger.info("visibilityPercentageNormalized: ${command.visibilityPercentageNormalized}")

                if (command.centerElement && visibility > 0.1 && retryCenterCount <= maxRetryCenterCount) {
                    if (element.isElementNearScreenCenter(direction, deviceInfo.widthGrid, deviceInfo.heightGrid)) {
                        return true
                    }
                    // norn#492: at the end of a list the target cannot reach the centre band, and the
                    // count-based exit below raced the time bound. End centring when a swipe moved
                    // nothing AND the target is proven fully visible at its container's end.
                    if (lastNotCentredBounds == element.bounds &&
                        ScrollEnd.isTargetFullyVisibleAtEnd(maestro.viewHierarchy().root, element.treeNode, direction)
                    ) {
                        logger.info("Centring ended: target fully visible, container did not move and renders nothing past its edge (norn#492; proves visibility, not centring or the logical end of a list) bounds=${element.bounds}")
                        return true
                    }
                    lastNotCentredBounds = element.bounds
                    retryCenterCount++
                } else if (visibility >= command.visibilityPercentageNormalized) {
                    return true
                }
            } catch (ignored: MaestroException.ElementNotFound) {
                logger.warn("Error: $ignored")
            }
            maestro.swipeFromCenter(
                direction,
                durationMs = command.scrollDuration.toLong(),
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
            )
        } while (System.currentTimeMillis() < endTime)

        val debugMessage = buildString {
            appendLine("Could not find a visible element matching selector: ${command.selector.description()}")
            appendLine("Tip: Try adjusting the following settings to improve detection:")
            appendLine("- `timeout`: current = ${command.timeout}ms → Increase if you need more time to find the element")
            val originalSpeed = command.originalSpeedValue?.toIntOrNull()
            val speedAdvice = if (originalSpeed != null && originalSpeed > 50) {
                "Reduce for slower, more precise scrolling to avoid overshooting elements"
            } else {
                "Increase for faster scrolling if element is far away"
            }
            appendLine("- `speed`: current = ${command.originalSpeedValue} (0-100 scale) → $speedAdvice")
            val waitSettleAdvice = if (command.waitToSettleTimeoutMs == null) {
                "Set this value (e.g., 500ms) if your UI updates frequently between scrolls"
            } else {
                "Increase if your UI needs more time to update between scrolls"
            }
            val waitToTimeSettleMessage = if (command.waitToSettleTimeoutMs != null) {
                "${command.waitToSettleTimeoutMs}ms"
            } else {
                "Not defined"
            }
            appendLine("- `waitToSettleTimeoutMs`: current = $waitToTimeSettleMessage → $waitSettleAdvice")
            appendLine("- `visibilityPercentage`: current = ${command.visibilityPercentage}% → Lower this value if you want to detect partially visible elements")
            val centerAdvice = if (command.centerElement) {
                "Disable if you don't need the element to be centered after finding it"
            } else {
                "Enable if you want the element to be centered after finding it"
            }
            appendLine("- `centerElement`: current = ${command.centerElement} → $centerAdvice")
        }
        throw MaestroException.ElementNotFound(
            message = "No visible element found: ${command.selector.description()}",
            maestro.viewHierarchy().root,
            debugMessage = debugMessage
        )
    }

    /**
     * norn#493: `scrollUntilVisible` with `progressBounded: true`. No count and no total clock: each
     * swipe must CHANGE the scroll container (bounds, ids and text of what it renders), or the command
     * fails at once. A changed container is progress and is logged with its first and last visible
     * labels before and after. An unchanged one is classified:
     *  - Android, nothing rendered past the edge being scrolled towards ⇒ the physical end, target absent;
     *  - Android, content still runs past that edge ⇒ the gesture or the driver stalled;
     *  - no scrollable container (iOS) ⇒ "no movement": an end and a stall cannot be told apart.
     * A found target keeps the existing visibility and centring rules; at a list end, centring ends as
     * in norn#492 (fully visible and nothing moved).
     */
    private val PROGRESS_CHANGE_BOUND_MS = 2000

    /** norn#515: a centring offset under this fraction of the axis is not swiped (touch slop: it would be a tap). */
    private val CENTRING_FLOOR = 0.05

    /** norn#512 (2): test hook; sees every Progress line the log gets. */
    internal var progressLogSink: ((String) -> Unit)? = null
    private fun progressLog(line: String) {
        logger.info(line)
        progressLogSink?.invoke(line)
    }

    /**
     * norn#515: a centring swipe travels only the target's SIGNED offset to the centre of its scroll container
     * ([container]; the screen when there is none), capped at 40% of the container's length (of the screen
     * axis when there is none): a target past the centre gets a reverse swipe. The finger starts at that
     * centre. null below [CENTRING_FLOOR] of the axis: a shorter swipe is under touch slop and lands as a TAP.
     * Only [direction]'s axis is used.
     */
    internal fun centringSwipe(target: UiElement, direction: SwipeDirection, width: Int, height: Int, container: Bounds? = null): Pair<Point, Point>? {
        val vertical = direction == SwipeDirection.UP || direction == SwipeDirection.DOWN
        val (cx, cy) = centreOf(container, width, height)
        val axis = if (vertical) height else width
        // the finger moves the content: to bring the target to the centre it travels centre - target
        val offset = if (vertical) cy - (target.bounds.y + target.bounds.height / 2) else cx - (target.bounds.x + target.bounds.width / 2)
        if (kotlin.math.abs(offset) < axis * CENTRING_FLOOR) return null
        val cap = capFor(container, vertical, axis)
        val travel = offset.coerceIn(-cap, cap)
        val start = Point(cx, cy)
        return start to if (vertical) Point(cx, cy + travel) else Point(cx + travel, cy)
    }

    /** smithr: the step cap is 40% of the CONTAINER's length when there is one; 40% of the screen axis would leave a short list. */
    private fun capFor(container: Bounds?, vertical: Boolean, axis: Int): Int =
        ((if (container == null) axis else if (vertical) container.height else container.width) * 0.4).toInt()

    private fun centreOf(container: Bounds?, width: Int, height: Int): Pair<Int, Int> =
        if (container == null) width / 2 to height / 2
        else container.x + container.width / 2 to container.y + container.height / 2

    /**
     * norn#526 F2 (artha 48819772447 family/mar): the nudge for a target flush with an edge of its scroll
     * [container]. The DIRECTION comes from the edge: leading = forward (the search direction), trailing =
     * reverse; never from the clipped centre, which pushed a tall card further past the trailing edge. The
     * travel is the distance from the target's centre to the CONTAINER's centre, capped at the normal step;
     * null under [CENTRING_FLOOR], and for a target as long as the container (it cannot be brought whole).
     */
    internal fun nudgeSwipe(target: UiElement, direction: SwipeDirection, leading: Boolean, width: Int, height: Int, container: Bounds): Pair<Point, Point>? {
        val vertical = direction == SwipeDirection.UP || direction == SwipeDirection.DOWN
        val axis = if (vertical) height else width
        val length = if (vertical) target.bounds.height else target.bounds.width
        if (length >= (if (vertical) container.height else container.width)) return null
        val (cx, cy) = centreOf(container, width, height)
        val distance = kotlin.math.abs(if (vertical) cy - (target.bounds.y + target.bounds.height / 2) else cx - (target.bounds.x + target.bounds.width / 2))
        if (distance < axis * CENTRING_FLOOR) return null
        // a swipe UP/LEFT moves the finger towards lower coordinates
        val forward = if (direction == SwipeDirection.UP || direction == SwipeDirection.LEFT) -1 else 1
        val travel = (if (leading) forward else -forward) * minOf(distance, capFor(container, vertical, axis))
        val start = Point(cx, cy)
        return start to if (vertical) Point(cx, cy + travel) else Point(cx + travel, cy)
    }

    /**
     * norn#526 F3: the edge nudge is OPT-IN, default off (artha 48819772447 went red with it on). Enable with
     * the environment variable MAESTRO_NORN_EDGE_NUDGE=1. Off, a target flush with its container's edge is
     * judged on its reported bounds, as before norn#526.
     */
    internal var edgeNudge: Boolean = System.getenv("MAESTRO_NORN_EDGE_NUDGE") == "1"

    private fun scrollUntilVisibleProgressBounded(command: ScrollUntilVisibleCommand): Boolean {
        val direction = command.direction.toSwipeDirection()
        val deviceInfo = maestro.deviceInfo()
        var swipes = 0
        // norn#506 (b): what the last moving swipe showed stays put (a tab bar, a header) covers the list
        var fixed: List<FixedElements.Fixed>? = null
        // the last FULL read (a near-side find returns the element alone), for the target's ancestors
        var lastScreen: TreeNode? = null
        // norn#512 (2): the one computation the loop decides on, shared with the Progress log
        fun decide(element: UiElement): ProgressBounds.Decision {
            val raw = element.getVisiblePercentage(deviceInfo.widthGrid, deviceInfo.heightGrid)
            val known = fixed ?: return ProgressBounds.Decision(raw, null, raw)
            val clear = FixedElements.visibleFraction(element.bounds, element.treeNode, known, deviceInfo.widthGrid, deviceInfo.heightGrid, listOfNotNull(lastScreen))
            return ProgressBounds.Decision(raw, clear, minOf(raw, clear))
        }
        fun visibilityOf(element: UiElement): Double {
            val d = decide(element)
            val clear = d.fixedClear
            if (clear == null || clear >= d.raw) return d.raw
            val covers = FixedElements.covering(element.bounds, element.treeNode, fixed!!, listOfNotNull(lastScreen)).joinToString { "${it.label} ${it.bounds}" }
            logger.info("Visibility (norn#506 fixed elements): ${"%.0f".format(d.raw * 100)}% on screen, ${"%.0f".format(clear * 100)}% clear of what stays put while the list scrolls: $covers; target ${element.bounds}")
            return clear
        }
        /**
         * norn#512 (2): per target, the tallest height seen, for Android clipping. Keyed by id|text|class, so
         * rows that share a resource-id (recycler rows) can learn a max height from a different, taller row and
         * report false clipping. Fine for unique headers such as visit-task-count.
         */
        val heights = mutableMapOf<String, Int>()
        // norn#515: where the target was last seen on screen (>10% visible), before the swipe now under way
        var seenAt: Bounds? = null
        // norn#526: the one reverse nudge for a target clipped at the trailing edge has been spent
        var trailingNudged = false
        // norn#515: the hierarchy read before and after the last swipe that changed the screen
        var lastSwipe: Pair<TreeNode, TreeNode>? = null
        // norn#515: the last sighting that was lost, appended to a later failure
        var lostNote = ""
        // norn#526 (B): where the target was when the last edge nudge was sent; a nudge that made it worse ends nudging
        var nudgedAt: Bounds? = null
        var nudgeOff = false
        var nudgeNote = ""

        while (true) {
            val found = try {
                findElement(command.selector, command.optional, 500).element
            } catch (ignored: MaestroException.ElementNotFound) {
                null
            }
            val decision = found?.let { decide(it) }
            // norn#526 (B): after a nudge the target must be at least as visible along the scroll axis as before it
            nudgedAt?.let { prev ->
                val vertical = direction == SwipeDirection.UP || direction == SwipeDirection.DOWN
                fun length(b: Bounds) = if (vertical) b.height else b.width
                val now = found?.bounds
                if (now == null || length(now) < length(prev)) {
                    nudgeOff = true
                    nudgeNote = "; the edge nudge made ${command.selector.description()} worse ($prev -> ${now ?: "gone"}), nudging stopped (norn#526)"
                    progressLog("Progress (norn#526) swipe $swipes $direction: the edge nudge made the target worse ($prev -> ${now ?: "gone"}); no more nudges")
                }
                nudgedAt = null
            }
            // norn#515 (artha 48819772447): a target seen and gone after the next swipe may have been thrown past, or
            // replaced (an infinite list swaps its footer for a spinner, then pages in more). Neither is decided here:
            // the search goes on, bounded by progress, and a later failure carries the sighting as evidence.
            if (found == null && seenAt != null) {
                val (nBefore, nAfter) = lastSwipe!!.let { (b, a) -> b.aggregate().size to a.aggregate().size }
                lostNote = "; ${command.selector.description()} was seen at $seenAt before swipe $swipes, lost after it (hierarchy nodes $nBefore → $nAfter)"
                progressLog("Progress (norn#515) swipe $swipes $direction: target seen at $seenAt gone (hierarchy nodes $nBefore → $nAfter), searching on")
                seenAt = null
            }
            // norn#515: the travel that brings a visible, off-centre target to the screen centre (null: a normal step)
            var centring: Pair<Point, Point>? = null
            // norn#526: Android bounds are clipped to the scroll container; flush with its leading edge may be a tail
            var clipped = false
            if (found != null) {
                val visibility = visibilityOf(found)
                seenAt = if (visibility > 0.1) found.bounds else null
                val nudging = edgeNudge && !nudgeOff && deviceInfo.platform == Platform.ANDROID
                val root = if (nudging || command.centerElement) maestro.viewHierarchy().root else null
                val container = root?.let { ScrollEnd.containerOf(it, found.treeNode) }
                val edge = if (!nudging || root == null) null else when {
                    ScrollEnd.touchesContainerLeadingEdge(root, found.treeNode, direction) -> "leading"
                    // one bounded reverse nudge only: content past the trailing edge is behind the search
                    !trailingNudged && ScrollEnd.touchesContainerTrailingEdge(root, found.treeNode, direction) -> "trailing"
                    else -> null
                }
                clipped = edge != null && container != null
                val nudge = if (clipped && visibility > 0.1)
                    nudgeSwipe(found, direction, edge == "leading", deviceInfo.widthGrid, deviceInfo.heightGrid, container!!) else null
                if (clipped && visibility > 0.1 && nudge == null) {
                    progressLog("Progress (norn#526) target ${found.bounds} flush with the scroll container's $edge edge, but near its centre or as long as it: no nudge")
                    clipped = false
                }
                if (nudge != null) {
                    if (edge == "trailing") trailingNudged = true
                    nudgedAt = found.bounds
                    progressLog("Progress (norn#526) target ${found.bounds} flush with the scroll container's $edge edge: possibly clipped, nudging towards the centre")
                    centring = nudge
                } else if (command.centerElement && visibility > 0.1) {
                    if (found.isElementNearScreenCenter(direction, deviceInfo.widthGrid, deviceInfo.heightGrid)) return true
                    // Sub-floor (null) falls through to the normal step, never a pass. Unreachable today: an offset under
                    // the 5% floor is inside isElementNearScreenCenter's 20% margin, which returns above. This line must
                    // never widen what passes (smithr review: a pass here would skip the visibility requirement).
                    centring = centringSwipe(found, direction, deviceInfo.widthGrid, deviceInfo.heightGrid, container)
                } else if (visibility >= command.visibilityPercentageNormalized) {
                    return true
                }
            }

            val before = maestro.viewHierarchy().root
            // norn#512 (2): bounds evidence, once before the first swipe; after each swipe on the Progress line
            fun bounds(root: TreeNode, preSwipe: Boolean = false) = ProgressBounds.describe(root, found?.treeNode, found?.bounds,
                command.visibilityPercentageNormalized, deviceInfo.widthGrid, deviceInfo.heightGrid,
                decision, deviceInfo.platform == Platform.ANDROID, heights, preSwipe = preSwipe)
            if (swipes == 0) progressLog("Progress (norn#493) before first swipe $direction: ${bounds(before)}")
            val beforeSig = ScrollEnd.signature(before)
            if (centring != null) {
                progressLog("Progress (norn#515) centring swipe ${swipes + 1} $direction: ${centring.first} -> ${centring.second}, target ${found!!.bounds}")
                maestro.swipeBetween(centring.first, centring.second, durationMs = command.scrollDuration.toLong(), waitToSettleTimeoutMs = command.waitToSettleTimeoutMs)
            } else {
                maestro.swipeFromCenter(direction, durationMs = command.scrollDuration.toLong(), waitToSettleTimeoutMs = command.waitToSettleTimeoutMs, fixedMoves = true)
            }
            swipes++
            // The read straight after the gesture can precede the movement (the settle check sees two
            // equal stale reads). Progress is a CONDITION: wait for the screen to change, bounded by the
            // settle bound; an unchanged screen at that bound is "nothing moved" (norn#499).
            val changeBoundMs = (command.waitToSettleTimeoutMs ?: PROGRESS_CHANGE_BOUND_MS).toLong()
            val changeDeadline = System.currentTimeMillis() + changeBoundMs
            var after = maestro.viewHierarchy().root
            while (ScrollEnd.signature(after) == beforeSig && System.currentTimeMillis() < changeDeadline) {
                Thread.sleep(100)
                after = maestro.viewHierarchy().root
            }
            val (bFirst, bLast) = ScrollEnd.edgeLabels(before)
            val (aFirst, aLast) = ScrollEnd.edgeLabels(after)

            if (ScrollEnd.signature(after) != beforeSig) {
                lastSwipe = before to after
                progressLog("Progress (norn#493) swipe $swipes $direction: [$bFirst … $bLast] -> [$aFirst … $aLast] ${bounds(after, preSwipe = true)}")
                // iOS only (artha batch-1205a): Android reports bounds already clipped to the scroll container, so
                // nothing outside it can overlap a row; and its read includes the page BEHIND a sheet, which stays put
                // while the sheet scrolls and was learned as "fixed", covering the sheet's own fields (12 false reds).
                if (deviceInfo.platform == Platform.IOS) {
                    lastScreen = after
                    // norn#517: evidence counts only from a swipe in which something MOVED; with none, raw visibility
                    fixed = FixedElements.learn(before, after) ?: run {
                        progressLog("Progress (norn#517) swipe $swipes $direction: fixed-clear ignored, the screen changed but nothing moved; using raw visibility")
                        null
                    }
                }
                continue
            }

            // Nothing moved. A found, fully visible target at a proven end ends centring (norn#492).
            if (found != null && command.centerElement &&
                ScrollEnd.isTargetFullyVisibleAtEnd(after, found.treeNode, direction)
            ) {
                logger.info("Centring ended at the list end (norn#492/norn#493): target fully visible, nothing moved, bounds=${found.bounds}")
                return true
            }
            // norn#526: nothing moved, so the container is at its end and the flush bounds are the real ones
            if (found != null && clipped && visibilityOf(found) >= command.visibilityPercentageNormalized) {
                logger.info("Nudge ended (norn#526): nothing moved, target flush with the container edge is whole, bounds=${found.bounds}")
                return true
            }
            // norn#500: a found target already meeting the visibility threshold, on a screen a swipe can
            // no longer change, cannot be brought closer to the centre. That is exactly the guarantee of
            // the non-centring path, so it passes. (Before: reported "not found" with the target on
            // screen whenever the geometric end proof failed: iOS exposes no container, and Android
            // content flush with the edge.)
            if (found != null && command.centerElement) {
                val visibility = visibilityOf(found)
                if (visibility >= command.visibilityPercentageNormalized) {
                    logger.info("Centring ended (norn#500): nothing moved, target ${"%.0f".format(visibility * 100)}% visible, not centred, bounds=${found.bounds}")
                    return true
                }
            }
            val target = command.selector.description()
            val seen = if (found != null) " (found but ${"%.0f".format(visibilityOf(found) * 100)}% visible, below the threshold)" else ""
            val evidence = "after $swipes swipe(s) $direction; visible [$aFirst … $aLast]$seen$lostNote$nudgeNote"
            val message = when (ScrollEnd.containerAtEnd(after, direction)) {
                true -> "Reached the end of the scroll container; $target not present ($evidence) (norn#493)"
                false -> "Swipe moved nothing but the container is not at its end: stalled gesture or driver; $target not found ($evidence) (norn#493)"
                null -> "No movement: the swipe changed nothing and no scroll container is exposed to tell a list end from a stall; $target not found ($evidence) (norn#493)"
            }
            throw MaestroException.ElementNotFound(message = message, after, debugMessage = message)
        }
    }

    private fun hideKeyboardCommand(): Boolean {
        maestro.hideKeyboard()

        // Throw error in case keyboard is still visible
        if (maestro.isKeyboardVisible()) {
            throw MaestroException.HideKeyboardFailure(
                "Couldn't hide the keyboard. This can happen if the app uses a custom input or doesn't expose a standard dismiss action.",
                debugMessage = """
                    Instead of hideKeyboard, try tapping on non-interactive element to hide keyboard. Example:
 
                    - tapOn: 
                        text: 'Static Text on your screen'
                """.trimIndent()
            )
        }

        return true
    }

    private fun backPressCommand(): Boolean {
        maestro.backPress()
        return true
    }

    private suspend fun repeatCommand(command: RepeatCommand, maestroCommand: MaestroCommand, config: MaestroConfig?): Boolean {
        val maxRuns = command.times?.toDoubleOrNull()?.toInt() ?: Int.MAX_VALUE

        var counter = 0
        var metadata = getMetadata(maestroCommand)
        metadata = metadata.copy(
            numberOfRuns = 0,
        )

        var mutating = false

        // artha: a loop re-checks its condition every pass, so each check looks once (500ms, as
        // scrollUntilVisible does) instead of waiting out the 7s optional lookup. With 7s, a
        // `while: notVisible` loop paid 7s at the moment its element appeared.
        val checkCondition: () -> Boolean = {
            command.condition
                ?.evaluateScripts(jsEngine)
                ?.let { evaluateCondition(it, commandOptional = command.optional, timeoutMs = REPEAT_WHILE_LOOKUP_TIMEOUT_MS) } != false
        }

        // artha (smithr#1446): remember the last condition result. The loop checks the condition
        // BEFORE the turn count, so when it stops on `counter == maxRuns` with this still true, the
        // `while` never cleared: the loop ran out of turns. No extra lookup is spent to know that.
        var conditionHeld = true
        while (checkCondition().also { conditionHeld = it } && counter < maxRuns && currentCoroutineContext().isActive) {
            if (counter > 0) {
                command.commands.forEach { resetCommand(it) }
            }

            val mutated = runSubFlow(command.commands, config, null)
            mutating = mutating || mutated
            counter++

            metadata = metadata.copy(
                numberOfRuns = counter,
            )
            updateMetadata(maestroCommand, metadata)
        }

        if (counter == 0) {
            throw CommandSkipped
        }

        // artha (smithr#1446): `Repeat while … COMPLETED` used to cover two different endings, and a
        // loop that ran out of turns was read as "the element became visible" (artha#5189). Say which.
        if (command.condition != null && conditionHeld && counter >= maxRuns) {
            logger.warn("${command.description()} EXHAUSTED after $counter runs: its while-condition never cleared")
            metadata = metadata.copy(exhausted = true)
            updateMetadata(maestroCommand, metadata)
        }

        return mutating
    }

    private suspend fun retryCommand(command: RetryCommand, config: MaestroConfig?): Boolean {
        val maxRetries = (command.maxRetries?.toIntOrNull() ?: 1).coerceAtMost(MAX_RETRIES_ALLOWED)

        var attempt = 0
        while (attempt <= maxRetries) {
            try {
                return runSubFlow(command.commands, config, command.config)
            } catch (exception: Throwable) {
                if (attempt == maxRetries) {
                    logger.error("Max retries ($maxRetries) reached. Commands failed.", exception)
                    throw exception
                }

                val message =
                    "Retrying the commands due to an error: ${exception.message} while execution (Attempt ${attempt + 1})"
                logger.error("Attempt ${attempt + 1} failed for retry command", exception)
                insights.report(Insight(message = message, Insight.Level.WARNING))
            }
            attempt++
        }

        return false
    }

    private fun updateMetadata(rawCommand: MaestroCommand, metadata: CommandMetadata) {
        rawCommandToMetadata[rawCommand] = metadata
        onCommandMetadataUpdate(rawCommand, metadata)
    }

    private fun getMetadata(rawCommand: MaestroCommand) = rawCommandToMetadata.getOrPut(rawCommand) {
        CommandMetadata()
    }

    private fun resetCommand(command: MaestroCommand) {
        onCommandReset(command)

        (command.asCommand() as? CompositeCommand)?.let {
            it.subCommands().forEach { command ->
                resetCommand(command)
            }
        }
    }

    private suspend fun runFlowCommand(command: RunFlowCommand, config: MaestroConfig?): Boolean {
        return if (evaluateCondition(command.condition, command.optional)) {
            runSubFlow(command.commands, config, command.config)
        } else {
            throw CommandSkipped
        }
    }

    private fun evaluateCondition(
        condition: Condition?,
        commandOptional: Boolean,
        timeoutMs: Long? = null,
    ): Boolean {
        if (condition == null) {
            return true
        }

        condition.platform?.let {
            if (it != maestro.cachedDeviceInfo.platform) {
                return false
            }
        }

        condition.scriptCondition?.let { value ->
            // Note that script should have been already evaluated by this point

            if (value.isBlank()) {
                return false
            }

            if (value.equals("false", ignoreCase = true)) {
                return false
            }

            if (value == "undefined") {
                return false
            }

            if (value == "null") {
                return false
            }

            if (value.toDoubleOrNull() == 0.0) {
                return false
            }
        }

        condition.visible?.let {
            val found = isElementFoundForCondition(
                selector = it,
                timeoutMs = adjustedToLatestInteraction(timeoutMs ?: optionalLookupTimeoutMs),
                optional = commandOptional,
            )
            if (!found) {
                return false
            }
        }

        condition.notVisible?.let {
            val result = MaestroTimer.withTimeout(adjustedToLatestInteraction(timeoutMs ?: optionalLookupTimeoutMs)) {
                if (isElementFoundForCondition(selector = it, timeoutMs = 500L, optional = commandOptional)) {
                    // The element is still visible.
                    // Returning null to keep waiting.
                    null
                } else {
                    // Element was not visible, as we expected
                    true
                }
            }

            // Element was actually visible
            if (result != true) {
                return false
            }
        }

        return true
    }

    private suspend fun executeSubflowCommands(commands: List<MaestroCommand>, config: MaestroConfig?): Boolean {
        jsEngine.enterScope()

        return try {
            commands
                .mapIndexed { index, command ->
                    onCommandStart(index, command)

                    val evaluatedCommand = command.evaluateScripts(jsEngine)
                    val metadata = getMetadata(command)
                        .copy(
                            evaluatedCommand = evaluatedCommand,
                        )
                    updateMetadata(command, metadata)

                    return@mapIndexed try {
                        try {
                            executeCommand(evaluatedCommand, config)
                                .also {
                                    onCommandComplete(index, command)
                                }
                        } catch (exception: MaestroException) {
                            val isOptional =
                                command.asCommand()?.optional == true || command.elementSelector()?.optional == true
                            if (isOptional) throw CommandWarned(exception.message)
                            else throw exception
                        }
                    } catch (ignored: CommandWarned) {
                        // Swallow exception, but add a warning as an insight
                        logger.info("[Command execution subflow] CommandWarned: ${ignored.message}")
                        insights.report(Insight(message = ignored.message, level = Insight.Level.WARNING))
                        onCommandWarned(index, command)
                        false
                    } catch (ignored: CommandSkipped) {
                        // Swallow exception
                        logger.info("[Command execution subflow] CommandSkipped: ${ignored.message}")
                        onCommandSkipped(index, command)
                        false
                    } catch (e: Throwable) {
                        when (onCommandFailed(index, command, e)) {
                            ErrorResolution.FAIL -> throw e
                            ErrorResolution.CONTINUE -> {
                                // Do nothing
                                false
                            }
                        }
                    }
                }
                .any { it }
        } finally {
            jsEngine.leaveScope()
        }
    }

    private suspend fun runSubFlow(
        commands: List<MaestroCommand>,
        config: MaestroConfig?,
        subflowConfig: MaestroConfig?,
    ): Boolean {
        // Enter environment scope to isolate environment variables for this subflow
        jsEngine.enterEnvScope()
        return try {
            executeDefineVariablesCommands(commands, config)
            // filter out DefineVariablesCommand to not execute it twice
            val filteredCommands = commands.filter { it.asCommand() !is DefineVariablesCommand }

            var flowSuccess = false
            val onCompleteSuccess: Boolean
            try {
                val onStartSuccess = subflowConfig?.onFlowStart?.commands?.let {
                    executeSubflowCommands(it, config)
                } ?: true

                if (onStartSuccess) {
                    flowSuccess = executeSubflowCommands(filteredCommands, config)
                }
            } catch (e: Throwable) {
                throw e
            } finally {
                onCompleteSuccess = subflowConfig?.onFlowComplete?.commands?.let {
                    executeSubflowCommands(it, config)
                } ?: true
            }
            onCompleteSuccess && flowSuccess
        } finally {
            jsEngine.leaveEnvScope()
        }
    }

    private fun takeScreenshotCommand(command: TakeScreenshotCommand): Boolean {
        val pathStr = command.path + ".png"
        val fileSink = getFileSink(screenshotsDir, pathStr)

        val cropOn = command.cropOn
        if (cropOn == null) {
            maestro.takeScreenshot(fileSink, false)
        } else {
            val elementResult = findElement(cropOn, optional = command.optional)
            val bounds = elementResult.element.bounds
            if (bounds.width <= 0 || bounds.height <= 0) {
                throw MaestroException.AssertionFailure(
                    message = "Cannot crop screenshot: element '${cropOn.description()}' has invalid dimensions (width: ${bounds.width}, height: ${bounds.height}). The element must have positive width and height to crop the screenshot.",
                    hierarchyRoot = maestro.viewHierarchy().root,
                    debugMessage = "The takeScreenshot command with cropOn requires an element with positive dimensions. The found element has bounds: x=${bounds.x}, y=${bounds.y}, width=${bounds.width}, height=${bounds.height}."
                )
            }
            maestro.takeScreenshot(fileSink, false, bounds)
        }
        return false
    }

    private fun startRecordingCommand(command: StartRecordingCommand): Boolean {
        val pathStr = command.path + ".mp4"
        val fileSink = getFileSink(screenshotsDir, pathStr)
        screenRecording = maestro.startScreenRecording(fileSink)
        return false
    }

    private fun stopRecordingCommand(): Boolean {
        screenRecording?.close()
        return false
    }

    private fun eraseTextCommand(command: EraseTextCommand): Boolean {
        val charactersToErase = command.charactersToErase
        maestro.eraseText(charactersToErase ?: MAX_ERASE_CHARACTERS)
        maestro.waitForAppToSettle()

        return true
    }

    private fun pressKeyCommand(command: PressKeyCommand): Boolean {
        maestro.pressKey(command.code)

        return true
    }

    private fun openLinkCommand(command: OpenLinkCommand, config: MaestroConfig?): Boolean {
        maestro.openLink(command.link, config?.appId, command.autoVerify ?: false, command.browser ?: false)

        return true
    }

    private fun launchAppCommand(command: LaunchAppCommand): Boolean {
        try {
            if (command.clearKeychain == true) {
                maestro.clearKeychain()
            }
            if (command.clearState == true) {
                maestro.clearAppState(command.appId)
            }
        } catch (e: Exception) {
            logger.error("Failed to clear state", e)
            throw MaestroException.UnableToClearState("Unable to clear state for app ${command.appId}: ${e.message}", e)
        }

        try {
            // For testing convenience, default to allow all on app launch
            val permissions = command.permissions ?: mapOf("all" to "allow")
            maestro.setPermissions(command.appId, permissions)
        } catch (e: Exception) {
            logger.error("Failed to set permissions", e)
            throw MaestroException.UnableToSetPermissions("Unable to set permissions for app ${command.appId}: ${e.message}", e)
        }

        try {
            maestro.launchApp(
                appId = command.appId,
                launchArguments = command.launchArguments ?: emptyMap(),
                stopIfRunning = command.stopApp ?: true
            )
        } catch (e: Exception) {
            logger.error("Failed to launch app", e)
            throw MaestroException.UnableToLaunchApp("Unable to launch app ${command.appId}", cause = e)
        }

        return true
    }

    private fun setPermissionsCommand(command: SetPermissionsCommand): Boolean {
        try {
            maestro.setPermissions(command.appId, command.permissions)
        } catch (e: Exception) {
            throw MaestroException.UnableToSetPermissions("Unable to set permissions for app ${command.appId}: ${e.message}", e)
        }

        return true
    }

    private fun clearKeychainCommand(): Boolean {
        maestro.clearKeychain()

        return true
    }

    private fun inputTextCommand(command: InputTextCommand): Boolean {
        if (!maestro.isUnicodeInputSupported()) {
            val isAscii = Charsets.US_ASCII.newEncoder()
                .canEncode(command.text)

            if (!isAscii) {
                throw UnicodeNotSupportedError(command.text)
            }
        }

        maestro.inputText(command.text)

        return true
    }

    private fun inputTextRandomCommand(command: InputRandomCommand): Boolean {
        inputTextCommand(InputTextCommand(text = command.genRandomString()))

        return true
    }

    private fun assertCommand(command: AssertCommand): Boolean {
        return assertConditionCommand(
            command.toAssertConditionCommand()
        )
    }

    private fun tapOnElement(
        command: TapOnElementCommand,
        retryIfNoChange: Boolean,
        waitUntilVisible: Boolean,
        config: MaestroConfig?,
    ): Boolean {
        // norn#491: a target that is not found, or is lost before the tap lands, is judged by
        // unlessVisible: green ONLY on positive terminal evidence, red otherwise. No replay, no retry.
        val unless = command.unlessVisible
        if (unless == null) return tapOnElementOnce(command, retryIfNoChange, waitUntilVisible, config)
        return try {
            tapOnElementOnce(command, retryIfNoChange, waitUntilVisible, config)
        } catch (e: MaestroException) {
            if (e !is MaestroException.ElementNotFound && e !is MaestroException.ElementLostWhileStabilising) throw e
            val terminal = isElementFoundForCondition(selector = unless, timeoutMs = optionalLookupTimeoutMs, optional = false)
            if (!terminal) {
                logger.warn("Tap target ${command.selector.description()} gone and terminal state ${unless.description()} NOT visible (norn#491): failing")
                throw e
            }
            logger.info("Tap not needed: target ${command.selector.description()} gone, terminal state ${unless.description()} visible (norn#491; the caller's own assertion decides success)")
            false
        }
    }

    /**
     * Wait until the element is ready, tap it exactly once, then wait for the result. The last read of
     * its position is followed directly by the touch. That narrows the gap in which the screen can move
     * under the tap; it does not close it.
     */
    private fun tapWhenReady(command: TapWhenReadyCommand, appId: String?): Boolean {
        val timeoutMs = command.timeoutMs()
        val name = command.selector.description()
        val then = command.then

        fun fail(message: String, root: TreeNode? = null): Nothing = throw MaestroException.AssertionFailure(
            message = message,
            hierarchyRoot = root ?: maestro.viewHierarchy().root,
            debugMessage = "tapWhenReady failed. Check the UI hierarchy in debug artifacts for the state of the screen.",
        )

        var settleMs = 0L
        var moving = false
        val ready = when (val outcome = ReadyWait().await(
            timeoutMs = timeoutMs,
            needsEnabled = command.selector.enabled != false,
            onFirstSeen = { if (then != null && holdsNow(then)) fail("The result was already there before the tap, so it proves nothing: ${then.description()}. Nothing was tapped") },
            settle = {
                settleMs = measureTimeMillis {
                    // iOS answers a hierarchy only when the picture was still changing at its limit
                    moving = maestro.waitForAppToSettle(appId = appId) != null && maestro.cachedDeviceInfo.platform == Platform.IOS
                }
            },
            read = { waitMs -> lookUp(command.selector, waitMs) },
        )) {
            is ReadyWait.Ready -> outcome
            is ReadyWait.NotReady -> fail("Never ready to tap: $name: ${outcome.why} (waited ${outcome.elapsedMs} ms). Nothing was tapped")
        }

        if (moving) logger.warn("TAP-WHEN-READY $name: the screen was STILL CHANGING after ${settleMs}ms; tapping anyway")
        val point = ready.element.bounds.center()
        val tapMs = measureTimeMillis { maestro.tapNow(point, command.longPress) }
        timeMsOfLastInteraction = System.currentTimeMillis()
        logger.info("TAP-WHEN-READY $name read at ${ready.element.bounds}, tapped $point (reads=${ready.reads} waited=${ready.elapsedMs}ms settle=${settleMs}ms lastRead=${ready.lastReadMs}ms tap=${tapMs}ms)")

        if (then == null) {
            maestro.waitForAppToSettle()
            return true
        }

        // ONE read straight after the tap serves both: a result that shows only briefly, and where the
        // element is now (evidence for a tap that missed). Two reads would leave a gap that hides a toast.
        val screen = readScreenOrNull()
        val result = then.visible ?: then.notVisible!!
        if (screen != null && result.childOf == null && (findOn(screen, result) != null) == (then.visible != null)) return true
        val after = when {
            screen == null || command.selector.childOf != null -> "unknown"
            else -> findOn(screen, command.selector)?.bounds?.toString() ?: "gone"
        }
        if (!evaluateCondition(then, commandOptional = false, timeoutMs = timeoutMs)) {
            // Where the tap took the app, from the read straight after it and the one the failure needs anyway.
            val straightAfter = screen?.let { LandingScreen.atPoint(it.root, point) ?: "nothing labelled" } ?: "unknown"
            val now = readScreenOrNull()
            fail("Tapped $name, but the result never came: ${then.description()} (waited $timeoutMs ms). " +
                "Position read: ${ready.element.bounds}; tapped: $point; position straight after the tap: $after; " +
                "at the tap point straight after the tap: $straightAfter. Now ${now?.let { LandingScreen.describe(it.root, point) } ?: "the screen could not be read"}",
                now?.root)
        }
        return true
    }

    /** One read of the screen for evidence only: a failed read is "unknown", but an Error or an interrupt still stops the run. */
    private fun readScreenOrNull(): ViewHierarchy? = try {
        maestro.viewHierarchy()
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun findOn(screen: ViewHierarchy, selector: ElementSelector): UiElement? =
        buildFilter(selector).filterFunc(screen.aggregate()).firstOrNull()?.toUiElementOrNull()

    /** Whether [result] is true on the screen as it is now, without waiting. */
    private fun holdsNow(result: Condition): Boolean =
        result.visible?.let { lookUp(it, 0) != null } ?: (lookUp(result.notVisible!!, 0) == null)

    /**
     * The element as it is now. Where the device can resolve the selector it waits there for up to
     * [waitMs]; otherwise this is one read of the whole screen and the caller asks again.
     */
    private fun lookUp(selector: ElementSelector, waitMs: Long): UiElement? {
        if (selector.childOf != null) {
            // the parent is part of the read, so a child that arrives late is found on the next one
            return try {
                findElement(selector, optional = false, timeoutMs = 0).element
            } catch (_: MaestroException.ElementNotFound) {
                null
            }
        }
        val nearSide = if (maestro.isNearSideAvailable()) NearSideSelectors.from(selector) else null
        return maestro.findElementWithTimeout(
            timeoutMs = if (nearSide != null) waitMs else 0,
            filter = buildFilter(selector).filterFunc,
            nearSide = nearSide,
        )?.element
    }

    private fun tapOnElementOnce(
        command: TapOnElementCommand,
        retryIfNoChange: Boolean,
        waitUntilVisible: Boolean,
        config: MaestroConfig?,
    ): Boolean {
        val result = findElement(command.selector, optional = command.optional)


        // Handle element-relative tap if specified
        val relativePoint = command.relativePoint
        if (relativePoint != null) {
            val tapPoint = calculateElementRelativePoint(result.element, relativePoint)      
                  
            maestro.tap(
                x = tapPoint.x,
                y = tapPoint.y,
                retryIfNoChange = retryIfNoChange,
                longPress = command.longPress ?: false,
                tapRepeat = command.repeat,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs,
            )
        } else {
            // Default behavior: tap at element center
            maestro.tap(
                element = result.element,
                initialHierarchy = result.hierarchy,
                retryIfNoChange = retryIfNoChange,
                waitUntilVisible = waitUntilVisible,
                longPress = command.longPress ?: false,
                appId = config?.appId,
                tapRepeat = command.repeat,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs,
                candidates = result.candidates,
            )
        }

        return true
    }

    private fun tapOnPoint(
        command: TapOnPointCommand,
        retryIfNoChange: Boolean,
    ): Boolean {
        maestro.tap(
            x = command.x,
            y = command.y,
            retryIfNoChange = retryIfNoChange,
            longPress = command.longPress ?: false,
            tapRepeat = command.repeat,
        )

        return true
    }

    private fun tapOnPointV2Command(
        command: TapOnPointV2Command,
    ): Boolean {
        val point = command.point

        if (point.contains("%")) {
            val (percentX, percentY) = point
                .replace("%", "")
                .split(",")
                .map { it.trim().toInt() }

            if (percentX !in 0..100 || percentY !in 0..100) {
                throw MaestroException.InvalidCommand("Invalid point: $point")
            }

            maestro.tapOnRelative(
                percentX = percentX,
                percentY = percentY,
                retryIfNoChange = command.retryIfNoChange ?: false,
                longPress = command.longPress ?: false,
                tapRepeat = command.repeat,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
            )
        } else {
            val (x, y) = point.split(",")
                .map {
                    it.trim().toInt()
                }

            maestro.tap(
                x = x,
                y = y,
                retryIfNoChange = command.retryIfNoChange ?: false,
                longPress = command.longPress ?: false,
                tapRepeat = command.repeat,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
            )
        }

        return true
    }


    private fun findElement(
        selector: ElementSelector,
        optional: Boolean,
        timeoutMs: Long? = null,
    ): FindElementResult {
        val timeout =
            timeoutMs ?: adjustedToLatestInteraction(
                if (optional) optionalLookupTimeoutMs
                else lookupTimeoutMs,
            )

        val (description, filterFunc, candidatesFunc) = buildFilter(selector = selector)
        val debugMessage = """
            Element with $description not found. Check the UI hierarchy in debug artifacts to verify if the element exists.
            
            Possible causes:
            - Element selector may be incorrect - check if there are similar elements with slightly different names/properties.
            - Element may be temporarily unavailable due to loading state.
            - This could be a real regression that needs to be addressed.
        """.trimIndent()
        if (selector.childOf != null) {
            val parentViewHierarchy = findElementViewHierarchy(
                selector.childOf,
                timeout
            )
            return maestro.findElementWithTimeout(
                timeout,
                filterFunc,
                parentViewHierarchy
            )?.copy(candidates = candidatesFunc) ?: throw MaestroException.ElementNotFound(
                "Element not found: $description",
                parentViewHierarchy.root,
                debugMessage = debugMessage
            )
        }


        val exceptionDebugMessage = """
            Element with $description not found. Check the UI hierarchy in debug artifacts to verify if the element exists.
            
            Possible causes:
            - Element selector may be incorrect - check if there are similar elements with slightly different names/properties.
            - Element may be temporarily unavailable due to loading state.
            - This could be a real regression that needs to be addressed.
        """.trimIndent()
        return maestro.findElementWithTimeout(
            timeoutMs = timeout,
            filter = filterFunc
        )?.copy(candidates = candidatesFunc) ?: throw MaestroException.ElementNotFound(
            "Element not found: $description",
            maestro.viewHierarchy().root,
            debugMessage = exceptionDebugMessage
        )
    }

    /**
     * A condition's lookup: only whether the element is there matters, never the hierarchy. When
     * the driver can resolve the selector on the device it does (smithr#1184), and a miss costs
     * no hierarchy dump for the exception's debug artifacts. Otherwise this is findElement,
     * unchanged.
     */
    private fun isElementFoundForCondition(
        selector: ElementSelector,
        timeoutMs: Long,
        optional: Boolean,
    ): Boolean {
        val startMs = System.currentTimeMillis()
        val nearSide = if (maestro.isNearSideAvailable()) NearSideSelectors.from(selector) else null

        val found = if (nearSide != null) {
            maestro.findElementWithTimeout(
                timeoutMs = timeoutMs,
                filter = buildFilter(selector).filterFunc,
                nearSide = nearSide,
            ) != null
        } else {
            try {
                findElement(selector = selector, optional = optional, timeoutMs = timeoutMs)
                true
            } catch (_: MaestroException.ElementNotFound) {
                false
            }
        }

        logger.info(
            "Condition lookup: fastPath=${nearSide != null} found=$found " +
                "ms=${System.currentTimeMillis() - startMs} selector=${selector.description()}"
        )
        return found
    }

    private fun findElementViewHierarchy(
        selector: ElementSelector?,
        timeout: Long
    ): ViewHierarchy {
        if (selector == null) {
            return maestro.viewHierarchy()
        }
        val parentViewHierarchy = findElementViewHierarchy(selector.childOf, timeout)
        val (description, filterFunc) = buildFilter(selector = selector)
        val debugMessage = """
            Element with $description not found. Check the UI hierarchy in debug artifacts to verify if the element exists.
            
            Possible causes:
            - Element selector may be incorrect - check if there are similar elements with slightly different names/properties.
            - Element may be temporarily unavailable due to loading state.
            - This could be a real regression that needs to be addressed.
        """.trimIndent()
        return maestro.findElementWithTimeout(
            timeout,
            filterFunc,
            parentViewHierarchy
        )?.hierarchy ?: throw MaestroException.ElementNotFound(
            "Element not found: $description",
            parentViewHierarchy.root,
            debugMessage = debugMessage
        )
    }

    // internal for NearSideEquivalenceTest (smithr#1184)
    internal fun buildFilter(
        selector: ElementSelector,
    ): FilterWithDescription {
        val basicFilters = mutableListOf<ElementFilter>()
        val relativeFilters = mutableListOf<ElementFilter>()
        val descriptions = mutableListOf<String>()

        selector.textRegex
            ?.let {
                descriptions += "Text matching regex: $it"
                basicFilters += Filters.textMatches(it.toRegexSafe(REGEX_OPTIONS))
            }

        selector.idRegex
            ?.let {
                descriptions += "Id matching regex: $it"
                basicFilters += Filters.idMatches(it.toRegexSafe(REGEX_OPTIONS))
            }
        selector.size
            ?.let {
                descriptions += "Size: $it"
                basicFilters += Filters.sizeMatches(
                    width = it.width,
                    height = it.height,
                    tolerance = it.tolerance,
                ).asFilter()
            }

        selector.below
            ?.let {
                descriptions += "Below: ${it.description()}"
                relativeFilters += Filters.below(buildFilter(it).filterFunc)
            }

        selector.above
            ?.let {
                descriptions += "Above: ${it.description()}"
                relativeFilters += Filters.above(buildFilter(it).filterFunc)
            }

        selector.leftOf
            ?.let {
                descriptions += "Left of: ${it.description()}"
                relativeFilters += Filters.leftOf(buildFilter(it).filterFunc)
            }

        selector.rightOf
            ?.let {
                descriptions += "Right of: ${it.description()}"
                relativeFilters += Filters.rightOf(buildFilter(it).filterFunc)
            }

        selector.containsChild
            ?.let {
                descriptions += "Contains child: ${it.description()}"
                relativeFilters += Filters.containsChild(findElement(it, optional = false).element).asFilter()
            }

        selector.containsDescendants
            ?.let { descendantSelectors ->
                val descendantDescriptions = descendantSelectors.joinToString("; ") { it.description() }
                descriptions += "Contains descendants: $descendantDescriptions"
                relativeFilters += Filters.containsDescendants(descendantSelectors.map { buildFilter(it).filterFunc })
            }

        selector.traits
            ?.map {
                TraitFilters.buildFilter(it)
            }
            ?.forEach { (description, filter) ->
                descriptions += description
                basicFilters += filter
            }

        selector.enabled
            ?.let {
                descriptions += if (it) {
                    "Enabled"
                } else {
                    "Disabled"
                }
                basicFilters += Filters.enabled(it)
            }

        selector.selected
            ?.let {
                descriptions += if (it) {
                    "Selected"
                } else {
                    "Not selected"
                }
                basicFilters += Filters.selected(it)
            }

        selector.checked
            ?.let {
                descriptions += if (it) {
                    "Checked"
                } else {
                    "Not checked"
                }
                basicFilters += Filters.checked(it)
            }

        selector.focused
            ?.let {
                descriptions += if (it) {
                    "Focused"
                } else {
                    "Not focused"
                }
                basicFilters += Filters.focused(it)
            }

        selector.css
            ?.let {
                descriptions += "CSS: $it"
                basicFilters += Filters.css(maestro, it)
            }

        // Apply deepestMatchingElement only to basic filters, then intersect with relative filters
        val basicFilter = if (basicFilters.isNotEmpty()) {
            Filters.deepestMatchingElement(Filters.intersect(basicFilters))
        } else {
            { nodes -> nodes } // Identity filter if no basic filters
        }
        
        val allFilters = listOf(basicFilter) + relativeFilters
        var resultFilter = Filters.intersect(allFilters)
        val candidatesFilter = resultFilter

        resultFilter = selector.index
            ?.toDouble()
            ?.toInt()
            ?.let {
                Filters.compose(
                    resultFilter,
                    Filters.index(it)
                )
            } ?: Filters.compose(
            resultFilter,
            Filters.clickableFirst()
        )

        return FilterWithDescription(
            descriptions.joinToString(", "),
            resultFilter,
            candidatesFilter,
        )
    }

    private fun swipeCommand(command: SwipeCommand): Boolean {
        val elementSelector = command.elementSelector
        val direction = command.direction
        val startRelative = command.startRelative
        val endRelative = command.endRelative
        val start = command.startPoint
        val end = command.endPoint
        when {
            elementSelector != null && startRelative != null && endRelative != null -> {
                val found = findElement(elementSelector, optional = command.optional).element
                val info = maestro.deviceInfo()
                val (from, to) = try {
                    ElementSwipe.points(found.bounds, info.widthGrid, info.heightGrid, startRelative, endRelative, elementSelector.description())
                } catch (e: ElementSwipe.TooLittleOnScreen) {
                    throw MaestroException.AssertionFailure(
                        message = e.message!!,
                        hierarchyRoot = maestro.viewHierarchy().root,
                        debugMessage = "Scroll the element onto the screen before swiping inside it.",
                    )
                }
                logger.info("Swipe inside ${elementSelector.description()} at ${found.bounds}: $from -> $to")
                maestro.swipe(startPoint = from, endPoint = to, duration = command.duration, waitToSettleTimeoutMs = command.waitToSettleTimeoutMs)
            }

            elementSelector != null && direction != null -> {
                val uiElement = findElement(elementSelector, optional = command.optional)
                maestro.swipe(
                    direction,
                    uiElement.element,
                    command.duration,
                    waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
                )
            }

            startRelative != null && endRelative != null -> {
                maestro.swipe(
                    startRelative = startRelative,
                    endRelative = endRelative,
                    duration = command.duration,
                    waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
                )
            }

            direction != null -> maestro.swipe(
                swipeDirection = direction,
                duration = command.duration,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
            )

            start != null && end != null -> maestro.swipe(
                startPoint = start,
                endPoint = end,
                duration = command.duration,
                waitToSettleTimeoutMs = command.waitToSettleTimeoutMs
            )

            else -> error("Illegal arguments for swiping")
        }
        return true
    }

    private fun adjustedToLatestInteraction(timeMs: Long) = max(
        0,
        timeMs - (System.currentTimeMillis() - timeMsOfLastInteraction),
    )

    private fun copyTextFromCommand(command: CopyTextFromCommand): Boolean {
        val result = findElement(command.selector, optional = command.optional)
        copiedText = resolveText(result.element.treeNode.attributes)
            ?: throw MaestroException.UnableToCopyTextFromElement("Element does not contain text to copy: ${result.element}")

        jsEngine.setCopiedText(copiedText)

        return true
    }

    private fun setClipboardCommand(command: SetClipboardCommand): Boolean {
        copiedText = command.text
        jsEngine.setCopiedText(copiedText)

        return true
    }

    private fun resolveText(attributes: MutableMap<String, String>): String? {
        return if (!attributes["text"].isNullOrEmpty()) {
            attributes["text"]
        } else if (!attributes["hintText"].isNullOrEmpty()) {
            attributes["hintText"]
        } else {
            attributes["accessibilityText"]
        }
    }

    private fun pasteText(): Boolean {
        copiedText?.let { maestro.inputText(it) }
        return true
    }

    private fun getFileSink(parentPath: Path?, filePathStr: String): BufferedSink {
        // Work out relative v absolute input
        val resolvedFile = parentPath?.resolve(filePathStr)?.toFile() ?: File(filePathStr)
        val absoluteFile = resolvedFile.absoluteFile

        if(absoluteFile.parentFile.exists() || absoluteFile.parentFile.mkdirs()) {
            return resolvedFile
                .sink()
                .buffer()
        } else {
            throw MaestroException.DestinationIsNotWritable(
                "Unable to create directory for file: ${absoluteFile.parentFile.absolutePath}"
            )
        }
    }

    private suspend fun executeDefineVariablesCommands(commands: List<MaestroCommand>, config: MaestroConfig?) {
        commands.filter { it.asCommand() is DefineVariablesCommand }.takeIf { it.isNotEmpty() }?.let {
            executeCommands(
                commands = it,
                config = config,
                shouldReinitJsEngine = false
            )
        }
    }

    private object CommandSkipped : Exception()

    class CommandWarned(override val message: String) : Exception(message)

    data class CommandMetadata(
        val numberOfRuns: Int? = null,
        val evaluatedCommand: MaestroCommand? = null,
        val logMessages: List<String> = emptyList(),
        val insight: Insight = Insight("", Insight.Level.NONE),
        val aiReasoning: String? = null,
        val labeledCommand: String? = null,
        // artha (smithr#1446): a `repeat` with a `while` stopped because `times` ran out, not because
        // its condition cleared.
        val exhausted: Boolean = false,
    ) {
        /** The word the runners log when a command finishes: COMPLETED, or EXHAUSTED for a spent loop. */
        fun completionLabel(): String =
            if (exhausted) "EXHAUSTED after $numberOfRuns runs" else "COMPLETED"
    }

    enum class ErrorResolution {
        CONTINUE,
        FAIL
    }

    companion object {

        val REGEX_OPTIONS = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL, RegexOption.MULTILINE)

        private const val MAX_ERASE_CHARACTERS = 50
        private const val MAX_RETRIES_ALLOWED = 3
        private const val REPEAT_WHILE_LOOKUP_TIMEOUT_MS = 500L
        private val logger = LoggerFactory.getLogger(Orchestra::class.java)
    }

    // Remove pause/resume functions that were storing/restoring engine
    fun pause() {
        flowController.pause()
    }

    fun resume() {
        flowController.resume()
    }

    val isPaused: Boolean
        get() = flowController.isPaused
}

