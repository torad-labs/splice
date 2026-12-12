package splice.provider.codex.stream

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CodeModeFunctionOutputTest {
    @Test
    fun `a single text item is a string including empty text`() {
        for (value in listOf("", "Script terminated\nWall time 0.0 seconds\nOutput:\n")) {
            assertEquals(JsonPrimitive(value), CodeModeFunctionOutput.body(listOf(text(value))))
        }
    }

    @Test
    fun `text output beyond the Responses item limit keeps the actual text without empty entries`() {
        val empty = text("")
        val atLimit = List(16_384) { if (it == 0) text("header") else empty }
        assertEquals(JsonArray(atLimit), CodeModeFunctionOutput.body(atLimit))
        val overflow = atLimit + listOf(text(" "), text("tail"))
        assertEquals(JsonPrimitive("header\n \ntail"), CodeModeFunctionOutput.body(overflow) as? JsonPrimitive)
        val tiny = text("x")
        val output = CodeModeFunctionOutput.body(List(16_385) { tiny })
        assertEquals(JsonPrimitive("x\n".repeat(16_384) + "x"), output as? JsonPrimitive)
    }

    @Test
    fun `empty multiple and media content keep their item arrays`() {
        val image = Json.parseToJsonElement("""{"type":"input_image","image_url":"fixture"}""").jsonObject
        val audio = Json.parseToJsonElement("""{"type":"input_audio","audio_url":"fixture"}""").jsonObject
        for (items in listOf(emptyList(), listOf(text("one"), text("two")), listOf(image), listOf(audio))) {
            assertEquals(JsonArray(items), CodeModeFunctionOutput.body(items))
        }
    }

    private fun text(value: String): JsonObject = buildJsonObject {
        put("type", "input_text")
        put("text", value)
    }
}
