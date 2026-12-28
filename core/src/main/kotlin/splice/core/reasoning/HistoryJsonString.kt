package splice.core.reasoning

import splice.core.util.JsonWire
import splice.core.util.UTF8_ASCII_CEILING
import java.security.MessageDigest

// why: the extra code units an escape spells beyond the character it replaces, read from the JSON wire's own table so
// the length prefix and the written text cannot disagree. The slot past the ASCII range answers 0 for every other
// character, so one lookup classifies any char without a range branch.
private val ESCAPE_EXTRA = ByteArray(UTF8_ASCII_CEILING + 1) { code ->
    ((JsonWire.escape(code.toChar())?.length ?: 1) - 1).toByte()
}

/** Streams the existing length-prefixed JSON token without an escaped copy of a whole tool result.
 * The digest consumes UTF-16 code units, including lone surrogates, not UTF-8 wire text. */
internal class HistoryJsonString(private val encoding: ByteArray) {
    private val chars = CharArray(encoding.size / Char.SIZE_BYTES)

    fun write(text: String, digest: MessageDigest) {
        var length = 2L + text.length
        chunks(text) { count -> length += escapeExtra(count) }
        val tokenLength = Math.toIntExact(length)
        encoding[0] = 1
        for (index in 0 until Int.SIZE_BYTES) {
            val shift = (Int.SIZE_BYTES - 1 - index) * Byte.SIZE_BITS
            encoding[index + 1] = (tokenLength ushr shift).toByte()
        }
        var used = put('"', 1 + Int.SIZE_BYTES, digest)
        chunks(text) { count -> used = copy(count, used, digest) }
        used = put('"', used, digest)
        digest.update(encoding, 0, used)
    }

    private fun escapeExtra(count: Int): Int {
        var extra = 0
        for (index in 0 until count) extra += ESCAPE_EXTRA[minOf(chars[index].code, UTF8_ASCII_CEILING)]
        return extra
    }

    /** One code unit, flushing a full buffer first; returns the next write position. */
    private fun put(character: Char, position: Int, digest: MessageDigest): Int {
        var cursor = position
        if (cursor + Char.SIZE_BYTES > encoding.size) {
            digest.update(encoding, 0, cursor)
            cursor = 0
        }
        encoding[cursor++] = (character.code ushr Byte.SIZE_BITS).toByte()
        encoding[cursor++] = character.code.toByte()
        return cursor
    }

    /** The scratch's first [count] characters: each run that needs no escape goes in one tight loop, so the table
     *  is read once per character and the buffer's room is checked once per run, not once per code unit. */
    private fun copy(count: Int, position: Int, digest: MessageDigest): Int {
        var cursor = position
        var index = 0
        while (index < count) {
            if (cursor + Char.SIZE_BYTES > encoding.size) {
                digest.update(encoding, 0, cursor)
                cursor = 0
            }
            val stop = minOf(count, index + (encoding.size - cursor) / Char.SIZE_BYTES)
            while (index < stop && ESCAPE_EXTRA[minOf(chars[index].code, UTF8_ASCII_CEILING)].toInt() == 0) {
                val code = chars[index++].code
                encoding[cursor++] = (code ushr Byte.SIZE_BITS).toByte()
                encoding[cursor++] = code.toByte()
            }
            if (index < stop) {
                for (unit in checkNotNull(JsonWire.escape(chars[index++]))) cursor = put(unit, cursor, digest)
            }
        }
        return cursor
    }

    private inline fun chunks(text: String, consume: (Int) -> Unit) {
        var start = 0
        while (start < text.length) {
            val count = minOf(chars.size, text.length - start)
            text.toCharArray(chars, 0, start, start + count)
            consume(count)
            start += count
        }
    }
}
