package splice.codemode.bridge.stream

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.codemode.bridge.CodeModeImageSamples
import java.nio.ByteBuffer
import java.util.Base64

class CodeModeFunctionOutputTest {
    @Test
    fun `a non-image excerpt cannot become an image by being encoded as base64`() {
        val item = image("data:image/png;base64,aGVsbG8=")
        val expected = JsonArray(listOf(text(CodeModeImageSamples.NOTICE)))
        assertEquals(expected, CodeModeFunctionOutput.body(listOf(item)))
    }

    @Test
    fun `a flattened tool value keeps its pictures interleaved with multiline text`() {
        val first = CodeModeImageSamples.jpeg
        val second = CodeModeImageSamples.intact
        val middle = "a caption\n with spaces\n\nlast line"
        val value = "before\n$first\n$middle\n$second\nafter"
        val expected = listOf(text("before"), image(first), text(middle), image(second), text("after"))
        assertEquals(JsonArray(expected), CodeModeFunctionOutput.body(listOf(image(value))))
    }

    @Test
    fun `the truncated image alone becomes a notice among intact images and text`() {
        val good = CodeModeImageSamples.intact
        val cut = CodeModeImageSamples.excerpt
        val joined = image("before\n$cut\ncaption\n$good\nafter")
        val notice = text(CodeModeImageSamples.NOTICE)
        val expected = listOf(text("before"), notice, text("caption"), image(good), text("after"))
        assertEquals(JsonArray(expected), CodeModeFunctionOutput.body(listOf(joined)))
    }

    @Test
    fun `truncated PNG chunks or bad checksums cannot masquerade as a complete image`() {
        val png = CodeModeImageSamples.png
        val corrupt = listOf(
            png.copyOf().also { ByteBuffer.wrap(it).putInt(33, Int.MAX_VALUE) },
            png.copyOf().also { it[42] = it[42].inc() },
            png.copyOf(33) + png.takeLast(12).toByteArray(),
        )
        val cuts = (8 until png.size).map { png.copyOf(it) }
        for (bytes in cuts + corrupt) {
            val url = CodeModeImageSamples.url("png", bytes)
            val expected = JsonArray(listOf(text(CodeModeImageSamples.NOTICE)))
            assertEquals(expected, CodeModeFunctionOutput.body(listOf(image(url))))
        }
    }

    @Test
    fun `truncated JPEG GIF and WebP data cannot poison the next request`() {
        val samples = mapOf(
            "jpeg" to CodeModeImageSamples.encoded("jpeg", 8, 8),
            "gif" to CodeModeImageSamples.encoded("gif", 8, 8),
            "webp" to Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA=="),
        )
        for ((format, bytes) in samples) {
            val good = image(CodeModeImageSamples.url(format, bytes))
            val cut = image(CodeModeImageSamples.url(format, bytes.copyOf(bytes.size - 1)))
            val expected = JsonArray(listOf(good, text(CodeModeImageSamples.NOTICE)))
            assertEquals(expected, CodeModeFunctionOutput.body(listOf(good, cut)), format)
        }
    }

    @Test
    fun `malformed base64 is not forwarded or mixed into its caption`() {
        val notice = text(CodeModeImageSamples.NOTICE)
        val broken = image("data:image/png;base64,a?==\ncaption")
        assertEquals(JsonArray(listOf(notice, text("caption"))), CodeModeFunctionOutput.body(listOf(broken)))
    }

    @Test
    fun `ordinary URLs and text that mentions an image stay untouched`() {
        val items = listOf(
            image("https://example.invalid/image"),
            image(CodeModeImageSamples.intact),
            text("data:image/png;base64,AA==\ncaption"),
        )
        assertEquals(JsonArray(items), CodeModeFunctionOutput.body(items))
    }

    private fun image(url: String) = buildJsonObject {
        put("type", "input_image")
        put("image_url", url)
        put("detail", "original")
    }

    @Test
    fun `a single text item is a string including empty text`() {
        for (value in listOf("", "Script terminated\nWall time 0.0 seconds\nOutput:\n")) {
            assertEquals(JsonPrimitive(value), CodeModeFunctionOutput.body(listOf(text(value))))
        }
    }

    @Test
    fun `saved text output beyond the Responses item limit keeps the actual text without empty entries`() {
        val empty = text("")
        val atLimit = List(16_384) { if (it == 0) text("header") else empty }
        assertEquals(JsonArray(atLimit), CodeModeFunctionOutput.compact(JsonArray(atLimit)))
        val overflow = JsonArray(atLimit + listOf(text(" "), text("tail")))
        assertEquals(JsonPrimitive("header\n \ntail"), CodeModeFunctionOutput.compact(overflow) as? JsonPrimitive)
        val tiny = text("x")
        val output = CodeModeFunctionOutput.compact(JsonArray(List(16_385) { tiny }))
        assertEquals(JsonPrimitive("x\n".repeat(16_384) + "x"), output as? JsonPrimitive)
    }

    @Test
    fun `new output has no empty entries and stops at the limit Codex records a result under`() {
        val header = text("head")
        assertEquals(
            JsonArray(listOf(header, text("tail"))),
            CodeModeFunctionOutput.body(listOf(header, text(""), text("tail"))),
        )
        val half = "b".repeat(23_998)
        assertEquals(
            JsonArray(listOf(header, text("$half…1 tokens truncated…$half"))),
            CodeModeFunctionOutput.body(listOf(header, text("b".repeat(48_000)))),
        )
    }

    @Test
    fun `empty multiple and media content keep their item arrays`() {
        val image = Json.parseToJsonElement("""{"type":"input_image","image_url":"https://example.org/a"}""").jsonObject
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
