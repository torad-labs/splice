package splice.core.reasoning

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import kotlin.random.Random

class HistoryJsonStringTest {
    // The token is its kind byte, the JSON string's UTF-16 length (big endian) and its UTF-16 code units (big
    // endian), lone surrogates included. The library's own encoder spells the JSON string.
    private fun reference(text: String): ByteArray {
        val quoted = Json.encodeToString(String.serializer(), text)
        val token = ByteArray(1 + Int.SIZE_BYTES + quoted.length * Char.SIZE_BYTES)
        token[0] = 1
        for (index in 0 until Int.SIZE_BYTES) {
            token[index + 1] = (quoted.length ushr ((Int.SIZE_BYTES - 1 - index) * Byte.SIZE_BITS)).toByte()
        }
        quoted.forEachIndexed { index, character ->
            token[1 + Int.SIZE_BYTES + index * Char.SIZE_BYTES] = (character.code ushr Byte.SIZE_BITS).toByte()
            token[2 + Int.SIZE_BYTES + index * Char.SIZE_BYTES] = character.code.toByte()
        }
        return MessageDigest.getInstance("SHA-256").digest(token)
    }

    private fun written(text: String, writer: HistoryJsonString): ByteArray =
        MessageDigest.getInstance("SHA-256").also { writer.write(text, it) }.digest()

    private fun assertToken(text: String, writer: HistoryJsonString, label: String) {
        assertArrayEquals(reference(text), written(text, writer), label)
    }

    @Test
    fun `every UTF-16 code unit writes the token the JSON wire spells`() {
        val writer = HistoryJsonString(ByteArray(ENCODING_BYTES))
        for (code in 0..Char.MAX_VALUE.code) assertToken("<${code.toChar()}>", writer, "code unit $code")
    }

    @Test
    fun `escapes and wide characters keep the token exact across the encoding buffer and chunk edges`() {
        val writer = HistoryJsonString(ByteArray(ENCODING_BYTES))
        val tails = listOf("\u0001", "\n", "\"", "\\", "\u0001\u0002\u0003", "é", "🚀", "\uD800", "\uDC00", "中")
        val sizes = listOf(ENCODING_UNITS, 2 * ENCODING_UNITS).flatMap { edge -> edge - EDGE..edge + EDGE }
        for (size in sizes) {
            for (tail in tails) {
                assertToken("a".repeat(size) + tail + "z", writer, "$size units then ${tail.length} unit tail")
                assertToken(tail.repeat(size / tail.length + 1), writer, "$size units of the tail alone")
            }
        }
    }

    @Test
    fun `mixed text of every density writes the same token as a fresh writer and the reference`() {
        val random = Random(SEED)
        val alphabet = "ab cd\n\t\"\\\u0000\u001f\u007f\u0080é中🚀𐀀"
        val shared = HistoryJsonString(ByteArray(ENCODING_BYTES))
        repeat(MIXED_CASES) { case ->
            val density = random.nextInt(1, 40)
            val text = buildString {
                repeat(random.nextInt(0, 3 * ENCODING_BYTES)) {
                    append(if (random.nextInt(density) == 0) alphabet.random(random) else 'x')
                }
            }
            val fresh = written(text, HistoryJsonString(ByteArray(ENCODING_BYTES)))
            assertArrayEquals(fresh, written(text, shared), "case $case reuses a writer")
            assertArrayEquals(reference(text), fresh, "case $case")
        }
    }
}

// why: the production writer's scratch is 4 KiB, so two chunks of 2048 code units cover every flush edge.
private const val ENCODING_BYTES = 4096
private const val ENCODING_UNITS = ENCODING_BYTES / Char.SIZE_BYTES
private const val EDGE = 10
private const val MIXED_CASES = 300
private const val SEED = 20_261_215
