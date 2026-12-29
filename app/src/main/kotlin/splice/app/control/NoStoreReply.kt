// NEW: the JSON answer of the control routes whose bodies no cache may keep: the MCP access key and harness routes, the
// Desktop policy and the gateway page.
package splice.app.control

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject

/** [body] at [status], sent with `Cache-Control: no-store`. */
internal data class NoStoreReply(val status: HttpStatusCode, val body: JsonObject) {
    suspend fun send(call: ApplicationCall) {
        call.response.headers.append("Cache-Control", "no-store")
        call.respondText(body.toString(), ContentType.Application.Json, status)
    }
}
