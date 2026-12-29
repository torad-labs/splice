package splice.dialect.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The effort Claude Code names in output_config: the latest message that carries one, else the request's own. */
internal class ChatAskedEffort {
    fun of(raw: JsonObject?): String? =
        (raw?.get("messages") as? JsonArray)?.asReversed()?.firstNotNullOfOrNull(::namedIn) ?: namedIn(raw)

    private fun namedIn(element: JsonElement?): String? =
        (((element as? JsonObject)?.get("output_config") as? JsonObject)?.get("effort") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
}
