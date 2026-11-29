package splice.server.pool

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.share.RefusalVoice

/** Native OpenAI metadata from observed rows; no list request is made by this route. */
internal class PoolModelListing(private val voice: RefusalVoice) {
    suspend fun answer(call: ApplicationCall, observed: PoolObservation, id: String?, retryAfter: Long) {
        if (!observed.known) {
            unavailable(call, "no current upstream model list is available", retryAfter)
            return
        }
        val body = if (id == null) {
            buildJsonObject {
                put("object", "list")
                put("data", JsonArray(observed.rows.map(::wire)))
            }
        } else {
            observed.rows.firstOrNull { it.id == id }?.let(::wire)
        }
        if (body == null) {
            missing(call, observed, retryAfter)
        } else {
            call.respondText(JsonWire.string(body), ContentType.Application.Json)
        }
    }

    suspend fun missing(call: ApplicationCall, observed: PoolObservation?, retryAfter: Long) {
        if (observed?.known != true || observed.partial) {
            unavailable(call, "model availability is not known yet", retryAfter)
        } else {
            voice.refuse(call, HttpStatus.NOT_FOUND, "no current upstream lists the requested model")
        }
    }

    suspend fun unavailable(call: ApplicationCall, why: String, retryAfter: Long) {
        call.response.headers.append(HttpHeaders.RetryAfter, retryAfter.toString())
        voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, why)
    }

    private fun wire(row: PoolModelRow): JsonObject = JsonObject(row.fields + ("id" to JsonPrimitive(row.id)))
}
