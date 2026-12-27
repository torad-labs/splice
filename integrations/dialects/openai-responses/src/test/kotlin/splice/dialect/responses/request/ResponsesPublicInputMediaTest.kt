package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning

class ResponsesPublicInputMediaTest {

    @Test
    fun `generated message block order survives text image and file conversion`() {
        val variants = listOf("text", "image", "document")
        val orders = listOf(
            variants,
            listOf("document", "text", "image"),
            listOf("image", "document", "text"),
            listOf("text", "document", "image"),
            listOf("document", "image", "text"),
            listOf("image", "text", "document"),
        )

        orders.forEachIndexed { index, order ->
            val blocks = order.mapIndexed { blockIndex, kind ->
                when (kind) {
                    "text" -> """{"type":"text","text":"text-$index-$blockIndex"}"""
                    "image" -> """
                        {"type":"image","source":{"type":"url",
                        "url":"https://assets.invalid/$index-$blockIndex.png"}}
                    """.trimIndent()
                    else -> """
                        {"type":"document","source":{"type":"url",
                        "url":"https://assets.invalid/$index-$blockIndex.pdf","media_type":"application/pdf"}}
                    """.trimIndent()
                }
            }.joinToString(",")
            val request = build(
                """{"model":"m","max_tokens":100,"messages":[{"role":"user","content":[$blocks]}]}""",
            )
            val actual = request.getValue("input").jsonArray.map { item -> inputKind(item as JsonObject) }
            assertEquals(order, actual, "source order $order")
        }
    }

    private fun inputKind(item: JsonObject): String {
        val content = item["content"]
        if (content is kotlinx.serialization.json.JsonPrimitive) return "text"
        val part = (content as JsonArray).first().jsonObject
        return when (part["type"]?.jsonPrimitive?.content) {
            "input_image" -> "image"
            "input_file" -> "document"
            else -> error("unexpected content part $part")
        }
    }

    private fun build(body: String): JsonObject {
        val parsed = AnthropicParse.parseAnthropicBody(body)
        val options = BuildOptions(
            compact = false,
            models = ModelIds(original = "claude-openai--gpt-test", upstream = "gpt-test"),
            reasoning = RequestedReasoning(effort = null, summary = null, display = ReasoningDisplay.OFF),
            handoff = ReasoningHandoff(
                replay = InjectPriorReasoning(false),
                decode = { null },
            ),
        )
        return ResponsesRequestBuilder(
            ResponsesQuirks(providerTag = "openai", lite = ResponsesLiteQuirks()),
        ).build(parsed.typed, parsed.raw, options).req
    }
}
