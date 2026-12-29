package splice.app.provider.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** Replays exactly the assistant blocks the client read, and only ordinary Anthropic result fields. */
internal class CapturedMcpConversation(val session: String) {
    private val messages = mutableListOf<JsonObject>()

    suspend fun begin(rig: CapturedMcpRig): JsonObject {
        messages += message("user", JsonPrimitive("run the supplied source"))
        val blocks = rig.send(session, messages)
        messages += message("assistant", JsonArray(blocks))
        val use = blocks.single { it["type"] == JsonPrimitive("tool_use") }
        assertEquals("mcp__capture__inspect", use["name"]?.jsonPrimitive?.content)
        assertTrue(use.getValue("id").jsonPrimitive.content.startsWith("toolu_splice_"))
        return use
    }

    fun withResult(use: JsonObject, raw: JsonObject): List<JsonObject> {
        val result = buildJsonObject {
            put("type", "tool_result")
            put("tool_use_id", use.getValue("id"))
            put("content", raw.getValue("content"))
            put("is_error", raw.getValue("isError"))
        }
        return messages + message("user", JsonArray(listOf(result)))
    }

    suspend fun finish(rig: CapturedMcpRig, use: JsonObject, raw: JsonObject) {
        val resumed = withResult(use, raw)
        messages.clear()
        messages += resumed
        val blocks = rig.send(session, messages)
        assertTrue(blocks.none { it["type"] == JsonPrimitive("tool_use") }, blocks.toString())
        messages += message("assistant", JsonArray(blocks))
    }

    suspend fun next(rig: CapturedMcpRig) {
        messages += message("user", JsonPrimitive("continue"))
        val blocks = rig.send(session, messages)
        assertTrue(blocks.none { it["type"] == JsonPrimitive("tool_use") }, blocks.toString())
        messages += message("assistant", JsonArray(blocks))
    }

    private fun message(role: String, content: JsonElement): JsonObject = buildJsonObject {
        put("role", role); put("content", content)
    }
}
