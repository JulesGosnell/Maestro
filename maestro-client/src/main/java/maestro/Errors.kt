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

package maestro

sealed class MaestroException(override val message: String, cause: Throwable? = null) : RuntimeException(message, cause) {

    class UnableToLaunchApp(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class UnableToClearState(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class UnableToSetPermissions(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class AppCrash(message: String, cause: Throwable? = null): MaestroException(message, cause)

    /** norn#525: a gesture was sent and its sending failed; it may have landed. The step fails. */
    class GestureFailed(message: String, cause: Throwable? = null): MaestroException(message, cause)

    class DriverTimeout(message: String, val debugMessage: String? = null, cause: Throwable? = null): MaestroException(message, cause)

    open class AssertionFailure(
        message: String,
        val hierarchyRoot: TreeNode,
        val debugMessage: String,
        cause: Throwable? = null,
    ) : MaestroException(message, cause)

    class ElementNotFound(
        message: String,
        hierarchyRoot: TreeNode,
        debugMessage: String,
        cause: Throwable? = null,
    ) : AssertionFailure(message, hierarchyRoot, debugMessage, cause)

    class CloudApiKeyNotAvailable(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class DestinationIsNotWritable(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class UnableToCopyTextFromElement(message: String, cause: Throwable? = null): MaestroException(message, cause)

    class InvalidCommand(
        message: String,
        cause: Throwable? = null,
    ) : MaestroException(message, cause)

    class HideKeyboardFailure(message: String, cause: Throwable? = null, val debugMessage: String) : MaestroException(message, cause)

    class NoRootAccess(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class UnsupportedJavaVersion(message: String, cause: Throwable? = null) : MaestroException(message, cause)

    class MissingAppleTeamId(message: String, cause: Throwable? = null): MaestroException(message, cause)

    class IOSDeviceDriverSetupException(message: String, cause: Throwable? = null): MaestroException(message, cause)

    /** smithr: an iOS element tap whose target's bounds never stopped moving (TapStableBounds). */
    class ElementStillMoving(message: String) : MaestroException(message)

    /** smithr: an iOS element tap whose target stopped resolving to exactly one node while its bounds were awaited. */
    class ElementLostWhileStabilising(message: String) : MaestroException(message)
}

sealed class MaestroDriverStartupException(override val message: String, cause: Throwable? = null): RuntimeException(message, cause) {
    class AndroidDriverTimeoutException(message: String, cause: Throwable? = null): MaestroDriverStartupException(message, cause)
    class AndroidInstrumentationSetupFailure(message: String, cause: Throwable? = null): MaestroDriverStartupException(message, cause)

    /** A bring-up step blocked past its deadline (smithr#1245). Deliberately NOT an IOException, so the
     *  catch-IOException-and-carry-on blocks around uninstall/package checks cannot swallow it. */
    class BringupStepTimeoutException(
        val phase: String,
        val step: String,
        val timeoutMs: Long,
        val elapsedMs: Long,
    ): MaestroDriverStartupException(
        "$phase: step '$step' exceeded ${if (timeoutMs % 1000 == 0L) "${timeoutMs / 1000}s" else "${timeoutMs}ms"} (gave up after ${elapsedMs} ms)"
    )
}
