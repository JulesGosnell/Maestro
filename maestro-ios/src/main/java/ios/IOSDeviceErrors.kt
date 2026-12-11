package ios

sealed class IOSDeviceErrors : Throwable() {
    data class AppCrash(val errorMessage: String): IOSDeviceErrors()
    data class OperationTimeout(val errorMessage: String): IOSDeviceErrors()
    /** norn#525: a host gesture was sent and then failed; it may have landed, and its step fails. */
    data class GestureFailed(val errorMessage: String): IOSDeviceErrors() {
        override val message: String get() = errorMessage
    }
}