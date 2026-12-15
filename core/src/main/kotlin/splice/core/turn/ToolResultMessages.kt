package splice.core.turn

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars

private const val RESULT_CONTENT = "content"

/** Only result text consumes budget. Opaque media, IDs, metadata, prompts and assistant calls pass through. */
internal class ToolResultMessages(private val policy: ToolSurfaceRules, private val compactor: ToolResultCompactor) {
    fun shape(messages: JsonArray, chat: Boolean): JsonArray = JsonArray(
        messages.map { element ->
            val message = element as? JsonObject
            when {
                message == null -> element
                !chat -> anthropic(message)
                JsonScalars.strIfString(message["role"]) == "tool" -> result(message)
                else -> message
            }
        },
    )

    private fun anthropic(message: JsonObject): JsonObject {
        val blocks = message[RESULT_CONTENT] as? JsonArray ?: return message
        val shaped = blocks.map { block ->
            if (block is JsonObject && JsonScalars.strIfString(block["type"]) == "tool_result") {
                result(block)
            } else {
                block
            }
        }
        return JsonObject(message + (RESULT_CONTENT to JsonArray(shaped)))
    }

    private fun result(block: JsonObject): JsonObject {
        val content = block[RESULT_CONTENT]
        val shaped = when {
            content is JsonArray -> parts(content)
            content is JsonPrimitive && content.isString ->
                JsonPrimitive(compactor.compact(JsonScalars.strIfString(content), policy).text)
            else -> return block
        }
        return JsonObject(block + (RESULT_CONTENT to shaped))
    }

    private fun parts(blocks: JsonArray): JsonArray {
        val texts = blocks.mapNotNull(::text)
        val values = compactor.parts(texts, policy).iterator()
        return JsonArray(
            blocks.map { block ->
                if (block is JsonObject && text(block) != null) {
                    JsonObject(block + ("text" to JsonPrimitive(values.next())))
                } else {
                    block
                }
            },
        )
    }

    private fun text(block: JsonElement): String? {
        if (block !is JsonObject || JsonScalars.strIfString(block["type"]) != "text") return null
        val text = block["text"] as? JsonPrimitive
        return if (text?.isString == true) JsonScalars.strIfString(text) else null
    }
}
