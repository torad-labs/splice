package splice.mods.ui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import splice.core.util.JsonScalars

/** A failed hook or a malformed reply is never reported as an empty, successful app response. */
public class ModUiReplies(private val app: ModApp) {
    public fun command(value: JsonElement): JsonObject {
        val answer = value as? JsonObject ?: app.refuse("expected a command answer")
        if (!string(answer["text"])) app.refuse("expected command text")
        return answer
    }

    public fun render(value: JsonElement): JsonObject {
        val answer = value as? JsonObject ?: app.refuse("expected a render answer")
        if (!string(answer["html"]) || !string(answer["title"])) app.refuse("expected HTML and a title")
        if ("height" in answer && !positive(answer["height"])) app.refuse("expected a positive height")
        return answer
    }

    public fun tool(value: JsonElement): JsonObject {
        val answer = value as? JsonObject ?: app.refuse("expected a tool result")
        val content = answer["content"] as? JsonArray ?: app.refuse("expected tool content")
        if (!content.all { it is JsonObject && validBlock(it) }) app.refuse("invalid content or undeclared view")
        val error = answer["isError"]
        if (error != null && !flag(error)) app.refuse("expected a boolean isError")
        checkMetadata(answer)
        return answer
    }

    private fun checkMetadata(answer: JsonObject) {
        for (key in listOf("structuredContent", "_meta")) {
            if (key in answer && answer[key] !is JsonObject) app.refuse("expected an object for $key")
        }
    }

    private fun validBlock(block: JsonObject): Boolean = when (JsonScalars.strIfString(block["type"])) {
        "text" -> string(block["text"])
        "resource_link" -> {
            val uri = JsonScalars.strIfString(block["uri"])
            val known = !uri.startsWith("ui://") || app.declaration("views", "uri", uri) != null
            uri.isNotEmpty() && known && string(block["name"])
        }
        else -> false
    }

    public fun positive(value: JsonElement?): Boolean =
        number(value)?.let { it > 0 } == true

    public fun number(value: JsonElement?): Double? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

    public fun flag(value: JsonElement?): Boolean =
        value is JsonPrimitive && !value.isString && value.booleanOrNull != null

    public fun string(value: JsonElement?): Boolean = value is JsonPrimitive && value.isString
}
