package splice.control.mcp.hub

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

/** A route with no holder owns no generation, so it is left out; a malformed one fails the whole read closed. */
internal class HubFrontRoutes {
    fun read(saved: JsonObject): List<HubRoute>? {
        val routes = saved[HubFields.ROUTES] as? JsonObject ?: return null
        return routes.values.filterNot { value -> value is JsonObject && holderless(value) }
            .map(::route)
            .takeUnless { decoded -> decoded.any { it == null } }
            ?.filterNotNull()
    }

    /** No holder yet, or none since its holder stopped for idleness: the front clears both fields together, and the
     *  route's sessions stay bound to it until their next call starts another. */
    fun holderless(route: JsonObject): Boolean =
        !JsonScalars.str(route, HubFields.SERVER).isNullOrEmpty() &&
            listOf(HubFields.SOCKET, HubFields.GENERATION).all { field ->
                route[field] == null || route[field] == JsonNull
            }

    private fun route(value: JsonElement): HubRoute? = (value as? JsonObject)?.let { body ->
        val server = JsonScalars.str(body, HubFields.SERVER)?.takeIf(String::isNotEmpty)
        val socket = JsonScalars.str(body, HubFields.SOCKET)?.takeIf(String::isNotEmpty)
        if (server != null && socket != null) {
            HubRoute(
                server,
                JsonScalars.str(body, HubFields.LAUNCH).orEmpty(),
                socket,
                body[HubFields.SHARED] != JsonPrimitive(false),
                JsonScalars.str(body, HubFields.GENERATION),
            )
        } else {
            null
        }
    }
}
