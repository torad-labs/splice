package splice.upstream.codemode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.JsonScalars
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class NativeCodeModeOutputTest {
    @Test
    fun `pure text gets native formatted middle truncation after its status header`() {
        val output = NativeCodeModeOutput.content(CodeModeStep.Completed("0123456789abcdefghij"), 1_550, 2)
        assertEquals("Script completed\nWall time 1.6 seconds\nOutput:\n", JsonScalars.str(output[0], "text"))
        assertEquals(
            "Warning: truncated output (original token count: 5)\nTotal output lines: 1\n\n" +
                "0123…3 tokens truncated…ghij",
            JsonScalars.str(output[1], "text"),
        )
    }

    @Test
    fun `UTF8 middle truncation keeps complete code points and zero budget retains the native marker`() {
        assertEquals("α…3 tokens truncated…θ", NativeCodeModeTruncation.text("αβγδεζηθ", 1))
        assertEquals("…2 tokens truncated…", NativeCodeModeTruncation.text("😀😀😀", 1))
        assertEquals("…3 tokens truncated…", NativeCodeModeTruncation.text("😀😀😀", 0))
    }

    @Test
    fun `mixed output keeps images and order while counting omitted audio and text`() {
        val image = media("input_image", "image_url", "data:image/png;base64,YQ==")
        val audio = media("input_audio", "audio_url", "data:audio/wav;base64,AAAA")
        val content = listOf(
            NativeCodeModeOutput.textItem("abcdefghijk"),
            image,
            audio,
            NativeCodeModeOutput.textItem("tail"),
        )
        val output = NativeCodeModeTruncation.content(content, 2)
        assertEquals("abcd…1 tokens truncated…hijk", JsonScalars.str(output[0], "text"))
        assertEquals(image, output[1])
        assertEquals("[omitted 1 text items ...]", JsonScalars.str(output[2], "text"))
        assertEquals("[omitted 1 audio items ...]", JsonScalars.str(output[3], "text"))
    }

    @Test
    fun `native failure text and original image support retain their meaning`() {
        val image = buildJsonObject {
            put("type", "input_image")
            put("image_url", "data:image/png;base64,YQ==")
            put("detail", "original")
        }
        val step = CodeModeStep.Completed("", "broken", listOf(image))
        val output = NativeCodeModeOutput.content(step, 0, supportsOriginal = false)
        assertEquals("Script failed\nWall time 0.0 seconds\nOutput:\n", JsonScalars.str(output[0], "text"))
        assertEquals("high", JsonScalars.str(output[1], "detail"))
        assertEquals("Script error:\nbroken", JsonScalars.str(output[2], "text"))
        assertEquals("original", JsonScalars.str(image, "detail"))
    }

    @Test
    fun `Opus duration keeps native codec delay at the model output budget boundary`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("native-audio-1s-opus.ogg")).use { it.readAllBytes() }
        val url = "data:audio/ogg;base64," + Base64.getEncoder().encodeToString(bytes)
        val audio = media("input_audio", "audio_url", url)
        // Untouched upstream codex-utils-audio + Symphonia 0.6 returns 11 for these exact bytes.
        assertEquals(11L, NativeCodeModeAudio.tokens(url))
        assertEquals(listOf(audio), NativeCodeModeTruncation.content(listOf(audio), 11))
        val omitted = NativeCodeModeTruncation.content(listOf(audio), 10).single()
        assertEquals("[omitted 1 audio items ...]", JsonScalars.str(omitted, "text"))
    }

    /** Each line is a name, the tokens codex-utils-audio 0.179.0 itself charges, and the recording's data URL. */
    @Test
    fun `every kind of recording costs what Codex charges for it`() {
        val rows = requireNotNull(javaClass.getResourceAsStream("native-audio-costs-0.179.tsv"))
            .bufferedReader().use { it.readLines() }.map { it.split('\t') }
        assertEquals(RECORDINGS, rows.size)
        assertEquals(RECORDINGS, rows.map { it.first() }.distinct().size, "each recording has its own name")
        rows.forEach { (name, tokens, url) ->
            assertEquals(tokens, NativeCodeModeAudio.tokens(url).toString(), name)
        }
        // Symphonia 0.6 refuses each of these, so Codex charges the data URL's own text.
        mapOf(
            "an mdhd cut short before its timescale" to url("audio/mp4", shortMediaHeader()),
            "an stts whose total overflows" to url("audio/mp4", overflowingSampleTable()),
            "an OpusHead packet of its signature alone" to url("audio/ogg", shortOpusHead()),
        ).forEach { (name, url) ->
            assertEquals(NativeCodeModeTruncation.tokens(url), NativeCodeModeAudio.tokens(url), name)
        }
    }

    private fun url(mime: String, bytes: ByteArray): String =
        "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)

    private fun words(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * Int.SIZE_BYTES).also { into -> values.forEach { into.putInt(it) } }.array()

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val payload = parts.fold(ByteArray(0)) { whole, part -> whole + part }
        return words(Int.SIZE_BYTES * 2 + payload.size) + type.toByteArray() + payload
    }

    private fun soundTrack(vararg media: ByteArray): ByteArray =
        box("trak", box("mdia", box("hdlr", words(0, 0), "soun".toByteArray()), *media))

    /** A fragmented track whose mdhd ends where its timescale should begin, before eight more bytes of another box. */
    private fun shortMediaHeader(): ByteArray =
        box("moov", box("mvex"), soundTrack(box("mdhd", words(0, 0, 0)), box("free", words(0, 0))))

    /** Two runs of samples, (2^32-1) of (2^32-1) ticks and 3 of (2^32-1), whose total is just past 2^64. */
    private fun overflowingSampleTable(): ByteArray = box(
        "moov",
        soundTrack(
            box("mdhd", words(0, 0, 0, 1, 0, 0)),
            box("minf", box("stbl", box("stts", words(0, 2, -1, -1, 3, -1)))),
        ),
    )

    /** An OpusHead packet of eight bytes on the first page, then the stream's last page at one second. */
    private fun shortOpusHead(): ByteArray =
        oggPage(flags = 2, granule = 0, "OpusHead".toByteArray()) + oggPage(flags = 4, granule = 48_000, ByteArray(0))

    private fun oggPage(flags: Byte, granule: Long, packet: ByteArray): ByteArray =
        ByteBuffer.allocate(OGG_HEADER + 1 + packet.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("OggS".toByteArray()).put(0).put(flags).putLong(granule)
            .putInt(1).putInt(0).putInt(0)
            .put(1).put(packet.size.toByte()).put(packet).array()

    @Test
    fun `audio named by file id costs the longest recording accepted`() {
        val audio = media("input_audio", "file_id", "file-1")
        assertEquals(listOf(audio), NativeCodeModeTruncation.content(listOf(audio), 12_000))
        val omitted = NativeCodeModeTruncation.content(listOf(audio), 11_999).single()
        assertEquals("[omitted 1 audio items ...]", JsonScalars.str(omitted, "text"))
    }

    private fun media(type: String, field: String, value: String): JsonObject = buildJsonObject {
        put("type", type)
        put(field, value)
    }
}

/** How many recordings native-audio-costs-0.179.tsv holds. */
private const val RECORDINGS = 36

/** An Ogg page's fixed header, segment count included. */
private const val OGG_HEADER = 27
