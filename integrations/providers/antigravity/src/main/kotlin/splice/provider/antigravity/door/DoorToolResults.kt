// NEW: desktop-antigravity (door chat). What Desktop Chat's tools returned, as agy can read it: each block of a
// `tool_result` becomes one MCP content item, an image as an image, so its base64 never reaches the model as text.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

/** Reads the `content` of an Anthropic `tool_result` block. */
internal class DoorToolResults {
    /** [content] as MCP content items, in order; one empty text item when the tool returned nothing. */
    fun items(content: JsonElement?): List<JsonObject> = when (content) {
        is JsonArray -> content.map(::item).ifEmpty { listOf(DoorToolRpc.text("")) }
        is JsonObject -> listOf(item(content))
        is JsonPrimitive, null -> listOf(DoorToolRpc.text(JsonScalars.str(content).orEmpty()))
    }

    /** [content] as text alone, each image named where it stood. */
    fun text(content: JsonElement?): String =
        items(content).joinToString("\n") { JsonScalars.str(it, ASK_TEXT) ?: "(image)" }.trim()

    /** The images of [content] as Anthropic blocks, for a prompt to carry beside its [text]. */
    fun images(content: JsonElement?): List<JsonElement> =
        (content as? JsonArray).orEmpty().filter { JsonScalars.str(it as? JsonObject, ASK_TYPE) == IMAGE && binary(it) }

    /** One block: text and images as they are. A payload agy's tools cannot return (a PDF) is only named, since its
     *  base64 would fill the context and say nothing; any other block is readable as its JSON. */
    private fun item(block: JsonElement): JsonObject {
        val fields = block as? JsonObject
        val type = JsonScalars.str(fields, ASK_TYPE)
        return when {
            type == ASK_TEXT -> DoorToolRpc.text(JsonScalars.str(fields, ASK_TEXT).orEmpty())
            !binary(block) -> DoorToolRpc.text(JsonWire.string(block))
            type == IMAGE -> image(fields?.get(IMAGE_SOURCE) as? JsonObject)
            else -> DoorToolRpc.text("(${type.orEmpty()} left out: agy takes only text and images from a tool)")
        }
    }

    private fun image(source: JsonObject?): JsonObject = buildJsonObject {
        put(ASK_TYPE, IMAGE)
        put("data", JsonScalars.str(source, "data"))
        put("mimeType", JsonScalars.str(source, "media_type"))
    }

    private fun binary(block: JsonElement): Boolean =
        JsonScalars.str((block as? JsonObject)?.get(IMAGE_SOURCE) as? JsonObject, ASK_TYPE) == "base64"
}

private const val IMAGE = "image"
private const val IMAGE_SOURCE = "source"
