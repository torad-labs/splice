// NEW: LAN share (docs/specs/lan-share.md). The share listener's own voice; the error shape and the type each status
// takes are RefusalVoice's (splice.http), written once and shared with server mode.
package splice.share.server

import io.ktor.server.application.ApplicationCall
import splice.http.RefusalVoice

/** The share listener's own voice. */
internal object ShareErrors {
    val voice = RefusalVoice(SHARE_ERROR_PREFIX)

    suspend fun refuse(call: ApplicationCall, status: Int, message: String) {
        voice.refuse(call, status, message)
    }
}

// What every error the share listener answers with starts with.
internal const val SHARE_ERROR_PREFIX = "splice share: "
