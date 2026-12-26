package splice.upstream.codemode

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NativeCodeModeHistoryTest {
    private val history = NativeCodeModeHistory()

    @Test
    fun `text is kept whole up to twelve thousand tokens and cut in the middle beyond them`() {
        val whole = "a".repeat(48_000)
        assertEquals(whole, history.text(whole))
        val half = "a".repeat(24_000)
        assertEquals("$half…1 tokens truncated…$half", history.text(whole + "a"))
    }

    @Test
    fun `the items of one result share the limit, images are free and empty text is dropped`() {
        val header = NativeCodeModeOutput.textItem("head")
        val image = buildJsonObject {
            put("type", "input_image")
            put("image_url", "data:image/png;base64,YQ==")
        }
        val items = listOf(
            header,
            NativeCodeModeOutput.textItem(""),
            NativeCodeModeOutput.textItem("b".repeat(48_000)),
            image,
            NativeCodeModeOutput.textItem("tail"),
        )
        val half = "b".repeat(23_998)
        assertEquals(
            listOf(
                header,
                NativeCodeModeOutput.textItem("$half…1 tokens truncated…$half"),
                image,
                NativeCodeModeOutput.textItem("[omitted 1 text items ...]"),
            ),
            history.content(items),
        )
    }
}
