// NEW: LAYOUT-01 — the reply and query helpers more than one control mount answers with, hoisted out of
// ControlServer with the mounts that share them.
package splice.app.control.mount

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// why: the ceiling on any ?tail a request names, so one call cannot make the daemon serialise a whole
// log or perf file into a single response.
private const val MAX_TAIL = 2_000

internal object ControlReplies {
    suspend fun respond(call: ApplicationCall, body: String) =
        call.respondText(body, ContentType.Application.Json)

    /** 503 with `{"error": message}`, for a route whose source has not started yet. */
    suspend fun unavailable(call: ApplicationCall, message: String) =
        call.respondText(
            buildJsonObject { put("error", message) }.toString(),
            ContentType.Application.Json,
            HttpStatusCode.ServiceUnavailable,
        )

    /** The query-param tail clamp, at [max]: /api/perf (UsageMount) takes the shared cap, the log routes (FleetMount)
     *  their own window (LogFileSource.LOG_MAX_LINES). */
    fun tail(call: ApplicationCall, default: Int, max: Int = MAX_TAIL): Int =
        (call.request.queryParameters["tail"]?.toIntOrNull() ?: default).coerceIn(1, max)
}
