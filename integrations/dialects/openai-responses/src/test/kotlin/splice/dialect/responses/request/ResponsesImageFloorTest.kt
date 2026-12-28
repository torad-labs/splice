// NEW (DR-155): the vendor minimum-edge floor on the Responses wire. This is the dialect the
// SHIPPED app/src/main/resources/splice.example.toml puts [providers.xai] on; the operator config behind the DR-152
// soak has it on openai-chat, so that particular failure reached xAI through ChatWireMapper. Both
// spellings are live, which is the argument for the constraint belonging to the VENDOR rather than
// to whichever dialect a head happens to select — GrokQuirks carries the identical floor.
//
// One arm still pins what DR-155 deliberately did NOT change: a compact turn drops every image with
// no probe at all. The other such pin — an unreadable tool_result image dropped in silence — was
// written to red when someone repaired it, and DR-164 is that repair, so it now asserts the marker.
//
package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.parse.AnthropicParse
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesRequestControlQuirks
import splice.dialect.responses.reasoning.InjectPriorReasoning
import splice.dialect.responses.reasoning.RequestEncryptedReasoning

class ResponsesImageFloorTest {
    @Test
    fun `incomplete images become notices in direct and structured tool input without losing other parts`() {
        val good = testPng
        val broken = TestResponsePhotos.partial
        val parts = """{"type":"text","text":"before"},
            {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$broken"}},
            {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$good"}},
            {"type":"text","text":"after"}"""
        val rendered = items(
            """{"model":"m","messages":[
                {"role":"user","content":[$parts]},
                {"role":"assistant","content":[{"type":"tool_use","id":"photo","name":"Read","input":{}}]},
                {"role":"user","content":[{"type":"tool_result","tool_use_id":"photo","content":[$parts]}]}
            ]}""",
            CODEX,
        )
        val marker = "original file"
        assertTrue(marker in rendered[1].toString(), "missing direct notice")
        val intact = "data:image/png;base64,$good"
        assertTrue(intact in rendered[2].toString())
        val output = rendered.last().getValue("output").jsonArray.map { it.jsonObject }
        assertEquals("before", output[0]["text"]?.jsonPrimitive?.content)
        assertTrue(marker in output[1].toString() && "image_url" !in output[1])
        assertEquals(intact, output[2]["image_url"]?.jsonPrimitive?.content)
        assertEquals("after", output[3]["text"]?.jsonPrimitive?.content)
    }

    // The honesty claim. Falling through to the existing marker would print "unsupported source",
    // which is false in a way an operator cannot debug: the source was read perfectly and the
    // BACKEND refused the size. Mutant: route the floor drop through imagePart's null.
    @Test
    fun `an undersized image says it was undersized, not that the source was unsupported`() {
        val items = floored(
            """{"model":"m","messages":[{"role":"user","content":[
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${png(1, 1)}"}}
            ]}]}""",
        )
        val text = items.single().textContent()
        assertEquals("[image omitted by claude-grok proxy: $FLOOR_REASON]", text)
        assertFalse(text.contains("unsupported source"), "the wrong story would be undebuggable: $text")
    }

    @Test
    fun `an image exactly at the floor still becomes an input_image`() {
        val items = floored(
            """{"model":"m","messages":[{"role":"user","content":[
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${png(8, 8)}"}}
            ]}]}""",
        )
        assertTrue(items.toString().contains("data:image/png;base64,${png(8, 8)}"), "8x8 must forward")
        assertFalse(items.toString().contains("omitted by"))
    }

    // THE DEFAULT IS THE SAFETY ARGUMENT: a head that did not opt in never decodes and never drops.
    // Mutant: give minImageEdgePx a non-null default.
    @Test
    fun `with no floor configured the same 1x1 becomes an input_image`() {
        val items = items(
            """{"model":"m","messages":[{"role":"user","content":[
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${png(1, 1)}"}}
            ]}]}""",
            CODEX,
        )
        assertTrue(items.toString().contains("data:image/png;base64,${png(1, 1)}"), "no floor, no drop")
        assertFalse(items.toString().contains("omitted by"))
    }

    // DR-164 + DR-155 together: the realistic mixed tool_result. TWO markers with their OWN counts
    // and OWN reasons, never one merged count — an undersized image read perfectly and the backend
    // refused the size, so calling it an unsupported source is a lie the operator cannot debug.
    @Test
    fun `an unreadable and an undersized tool_result image each get their own marker`() {
        val items = floored(
            """{"model":"m","messages":[
                {"role":"assistant","content":[{"type":"tool_use","id":"t8","name":"shot","input":{}}]},
                {"role":"user","content":[{"type":"tool_result","tool_use_id":"t8","content":[
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":""}},
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":"${png(1, 1)}"}}
                ]}]}
            ]}""",
        )
        val output = items.last().getValue("output").jsonArray.map { it.jsonObject }
        val markers = output.mapNotNull { it["text"]?.jsonPrimitive?.content }
        assertEquals(
            listOf(
                "[Image omitted: incomplete or invalid image data. Read the original file.]",
                "[1 image(s) from tool_result t8 omitted by claude-grok proxy: $FLOOR_REASON]",
            ),
            markers,
            "unreadable first, then the floor in tool-result order",
        )
    }

    @Test
    fun `an encoded word is not an image even without a measurable floor`() {
        val items = floored(
            """{"model":"m","messages":[{"role":"user","content":[
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGk="}}
            ]}]}""",
        )
        assertFalse("input_image" in items.toString())
        assertTrue("original file" in items.toString())
    }
}

private val FLOORED = ResponsesQuirks(
    providerTag = "claude-grok",
    lite = ResponsesLiteQuirks(),
    request = ResponsesRequestControlQuirks(minImageEdgePx = XAI_FLOOR),
)
private val CODEX = ResponsesQuirks(providerTag = "claudex", lite = ResponsesLiteQuirks())

private fun opts(compact: Boolean = false) = BuildOptions(
    compact = compact,
    models = ModelIds(
        original = "claude-grok--grok-4.6",
        upstream = "grok-4.6",
    ),
    reasoning = RequestedReasoning(
        effort = null,
        summary = null,
        display = ReasoningDisplay.TEXT,
    ),
    handoff = ReasoningHandoff(
        replay = InjectPriorReasoning(false),
        includeEncrypted = RequestEncryptedReasoning(!compact),
        decode = { data ->
            buildJsonObject { put("decoded", JsonPrimitive(data)) }
        },
    ),
    sessionId = null,
)

private fun items(
    json: String,
    quirks: ResponsesQuirks,
    options: BuildOptions = opts(),
): List<JsonObject> {
    val parsed = AnthropicParse.parseAnthropicBody(json)
    return ResponsesRequestBuilder(quirks).build(parsed.typed, parsed.raw, options)
        .req["input"]!!.jsonArray.map { it.jsonObject }
}

private fun floored(json: String): List<JsonObject> = items(json, FLOORED)

private fun JsonObject.textContent(): String = this["content"]?.jsonPrimitive?.content.orEmpty()

private fun png(w: Int, h: Int): String = TestResponsePhotos.encode("png", w, h)

private const val XAI_FLOOR = 8
private const val FLOOR_REASON = "image edge below this backend's 8px minimum"
