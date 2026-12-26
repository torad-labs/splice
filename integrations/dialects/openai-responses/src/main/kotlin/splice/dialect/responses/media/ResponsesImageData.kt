package splice.dialect.responses.media

import splice.core.media.ImageHeaderProbe
import splice.core.util.HandledFailures
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32

/** Check the container, not just the base64 or its dimensions. No pixel allocation or file access. */
internal object ResponsesImageData {
    private val headers = ImageHeaderProbe()
    private val inline = Regex("""^data:image/[\w.+-]++;base64,""", RegexOption.IGNORE_CASE)

    fun complete(url: String): Boolean {
        val start = inline.find(url)?.value?.length ?: return false
        val data = decodeImage(url, start) ?: return false
        return when (headers.probe(data)?.format) {
            "png" -> completePng(data)
            "jpeg" -> hasJpegEnd(data)
            "gif" -> data.last() == ';'.code.toByte()
            "webp" -> !shortWebp(data)
            else -> false
        }
    }

    // The longest signature, RIFF plus its size and WEBP type, spans 12 bytes (16 base64 characters).
    private const val SIGNATURE_CHARS = 16

    // Reject a non-image before copying its entire encoded string and allocating a decoded payload.
    // Matching the signature never suffices: every recognized file still undergoes full validation.
    private fun decodeImage(url: String, start: Int): ByteArray? = try {
        val decoder = Base64.getDecoder()
        val end = start + minOf(SIGNATURE_CHARS, url.length - start)
        val prefix = decoder.decode(url.substring(start, end))
        when {
            end == url.length -> prefix
            !headers.recognizes(prefix) -> null
            else -> decoder.decode(url.substring(start))
        }
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("responses.image.decode_base64", failure)
        null
    }

    // An EOI may be followed by padding or additional pictures.
    private fun hasJpegEnd(data: ByteArray): Boolean =
        (data.lastIndex downTo 1).any { data[it] == JPEG_END && data[it - 1] == JPEG_MARKER }

    private fun shortWebp(data: ByteArray): Boolean {
        val size = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(Int.SIZE_BYTES)
        return size.toUInt() > (data.size - WEBP_RIFF_PREAMBLE_BYTES).toUInt()
    }

    // Each PNG chunk is length, type, payload, CRC(type + payload); IEND is itself a complete chunk.
    private fun completePng(data: ByteArray): Boolean {
        val chunks = ByteBuffer.wrap(data).position(PNG_SIGNATURE_BYTES)
        val crc = CRC32()
        var hasData = false
        while (chunks.remaining() >= CHUNK_OVERHEAD) {
            val length = chunks.int
            val type = checkedChunk(chunks, length, crc) ?: break
            if (type == IDAT && length > 0) hasData = true
            if (type == IEND) return hasData && length == 0
        }
        return false
    }

    private fun checkedChunk(chunks: ByteBuffer, length: Int, crc: CRC32): Int? {
        if (length !in 0..(chunks.remaining() - TYPE_AND_CRC)) return null
        crc.reset()
        crc.update(chunks.array(), chunks.position(), Int.SIZE_BYTES + length)
        val type = chunks.int
        chunks.position(chunks.position() + length)
        return if (crc.value.toInt() == chunks.int) type else null
    }

    // why: PNG files open with an 8-byte signature before the first length-prefixed chunk.
    private const val PNG_SIGNATURE_BYTES = 8

    // why: every PNG chunk carries 4 length bytes, 4 ASCII type bytes and a 4-byte trailing CRC32.
    private const val CHUNK_OVERHEAD = 12

    // why: after reading a chunk's 4-byte length, at least 4 type bytes plus 4 CRC32 bytes must remain.
    private const val TYPE_AND_CRC = 8

    // why: big-endian ASCII 'IDAT'; a complete PNG holds at least one non-empty image-data chunk.
    private const val IDAT = 0x49444154

    // why: big-endian ASCII 'IEND', the zero-length trailer chunk that closes a complete PNG stream.
    private const val IEND = 0x49454E44

    // why: 0xFF introduces every JPEG marker byte, including the 0xFF 0xD9 end-of-image pair.
    private const val JPEG_MARKER: Byte = -1

    // why: 0xD9 is the second byte of JPEG's EOI (0xFF 0xD9) end-of-image marker.
    private const val JPEG_END: Byte = -39

    // why: RIFF's 4-byte tag plus 4-byte little-endian size precede the payload bytes that size counts.
    private const val WEBP_RIFF_PREAMBLE_BYTES = 8
}
