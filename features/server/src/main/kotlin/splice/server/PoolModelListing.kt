package splice.server

import io.ktor.http.ContentType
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
    suspend fun answer(call: ApplicationCall, observed: PoolObservation, id: String?) {
        if (!observed.known) {
            voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, "no current upstream model list is available")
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
            missing(call, observed)
        } else {
            call.respondText(JsonWire.string(body), ContentType.Application.Json)
        }
    }

    suspend fun missing(call: ApplicationCall, observed: PoolObservation) {
        if (!observed.known || observed.partial) {
            voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, "model availability is not known yet")
        } else {
            voice.refuse(call, HttpStatus.NOT_FOUND, "no current upstream lists the requested model")
        }
    }

    private fun wire(row: PoolModelRow): JsonObject = JsonObject(row.fields + ("id" to JsonPrimitive(row.id)))
}
