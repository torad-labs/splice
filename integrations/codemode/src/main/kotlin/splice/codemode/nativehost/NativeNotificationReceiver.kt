package splice.codemode.nativehost

import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeNotificationDelivery
import splice.upstream.codemode.NativeCodeModeNotifications

/** Runtime identity stays fixed while the provider resolves the current delivery owner at each notification. */
internal class NativeNotificationReceiver(
    private val sessionKey: String,
    private val cellId: String,
    private val remoteCellId: String,
    private val target: NativeCodeModeNotifications,
) {
    suspend fun deliver(request: JsonObject): NativeCodeModeNotificationDelivery {
        check(JsonScalars.str(request, "cellId") == remoteCellId) { "Native notification changed its cell" }
        val notification = NativeCodeModeNotification(
            sessionKey,
            cellId,
            checkNotNull(JsonScalars.str(request, "callId")),
            JsonScalars.str(request, "text").orEmpty(),
        )
        return Cancellables.runCatchingBestEffort {
            target.deliver(notification)
        }.getOrElse { failure ->
            HandledFailures.record("codemode.nativeNotification.deliver", failure)
            rejected()
        }
    }

    private fun rejected(): NativeCodeModeNotificationDelivery =
        NativeCodeModeNotificationDelivery.Rejected("code-mode notification delegate failed")
}
