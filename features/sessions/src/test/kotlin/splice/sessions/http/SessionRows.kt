package splice.sessions.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The rows of a sessions listing, each under its session's id. */
internal object SessionRows {
    fun of(routes: SessionsRoutes): Map<String, JsonObject> = Json.parseToJsonElement(routes.sessionsJson()).jsonObject
        .getValue("sessions").jsonArray
        .map { it.jsonObject }
        .associateBy { it.getValue("session_id").jsonPrimitive.content }
}
