// NEW: exact JSON body-literal encoding, independent of Gear chunk partitioning.
// 2026-12-24: it encodes a block of the text at a time into its chunker's buffer, from whichever char a chunk starts
// at. It streamed the whole literal through the chunker, which could then skip no text but the literal's opening.
package splice.head.trace.body

/** The place of a literal's opening quote, one before char 0; the closing quote's is one past the text's last char. */
internal const val TRACE_LITERAL_OPENS: Int = -1

/** Where a chunk starts or ends in its literal: the [char] whose bytes come next, a quote's place included, and the
 *  [skip] first bytes of it that the chunk before already holds. */
internal data class TraceMark(val char: Int, val skip: Int)

/** [text] as the JSON string literal a trace stores, encoded in UTF-8 into [bytes]. A lone surrogate is escaped, so it
 *  stays exact across a truncation boundary. */
internal class TraceLiteral(private val text: String, private val bytes: ByteArray) {
    private val chars = CharArray(TRACE_LITERAL_BLOCK_CHARS)
    private var count = 0

    /** The place after the last block's text, where the next block starts. */
    var next: Int = TRACE_LITERAL_OPENS
        private set

    /** Encodes the block of chars from place [from] on, each quote with the chars beside it, at byte [at], and returns
     *  the byte after it. Each char gets exactly the bytes [width] counts for it. No block starts on a pair's second
     *  half, which has no bytes of its own. */
    fun block(from: Int, at: Int): Int {
        count = at
        if (from == TRACE_LITERAL_OPENS) bytes[count++] = '"'.code.toByte()
        val first = maxOf(from, 0)
        var end = minOf(text.length, first + chars.size)
        // A block never ends between a pair's halves, so a half always meets its partner inside one block.
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        text.toCharArray(chars, 0, first, end)
        encode(end - first)
        next = end
        if (end == text.length) {
            bytes[count++] = '"'.code.toByte()
            next++
        }
        return count
    }

    /** How many bytes the char at place [index] encodes to; a surrogate pair counts all four at its first half. */
    fun width(index: Int): Int {
        if (index == TRACE_LITERAL_OPENS || index == text.length) return 1
        val char = text[index]
        return when {
            char.code < UTF8_ONE_BYTE_LIMIT -> asciiWidth(char.code)
            char.code < UTF8_TWO_BYTE_LIMIT -> 2
            !char.isSurrogate() -> UTF8_THREE_BYTES
            !paired(index) -> UNICODE_ESCAPE_BYTES
            else -> if (char.isHighSurrogate()) UTF8_PAIR_BYTES else 0
        }
    }

    private fun asciiWidth(code: Int): Int = when (TRACE_ASCII_SPELLINGS[code]) {
        SPELLED_AS_ITSELF -> 1
        SPELLED_IN_HEX -> UNICODE_ESCAPE_BYTES
        else -> 2
    }

    private fun paired(index: Int): Boolean = if (text[index].isHighSurrogate()) {
        index + 1 < text.length && text[index + 1].isLowSurrogate()
    } else {
        index > 0 && text[index - 1].isHighSurrogate()
    }

    /** Encodes the block's first [size] chars. */
    private fun encode(size: Int) {
        var k = 0
        while (k < size) {
            k = ascii(k, size)
            if (k < size) k = wide(k, size)
        }
    }

    /** Writes the block's ASCII chars from [k] on, each as itself or its escape, and returns the block index after
     *  them. */
    private fun ascii(k: Int, size: Int): Int {
        var at = k
        var n = count
        while (at < size && chars[at].code < UTF8_ONE_BYTE_LIMIT) {
            val code = chars[at++].code
            val spelling = TRACE_ASCII_SPELLINGS[code]
            if (spelling == SPELLED_AS_ITSELF) {
                bytes[n++] = code.toByte()
            } else if (spelling == SPELLED_IN_HEX) {
                count = n
                unicode(code)
                n = count
            } else {
                bytes[n++] = '\\'.code.toByte()
                bytes[n++] = spelling
            }
        }
        count = n
        return at
    }

    /** Writes block char [k], which is not ASCII, and returns the block index after it. */
    private fun wide(k: Int, size: Int): Int {
        val char = chars[k]
        when {
            char.code < UTF8_TWO_BYTE_LIMIT -> utf8(char.code, TRACE_UTF8_TWO_LEAD, 1)
            !char.isSurrogate() -> utf8(char.code, TRACE_UTF8_THREE_LEAD, 2)
            else -> return surrogate(k, size)
        }
        return k + 1
    }

    /** A high half followed by a low half is one code point in four bytes; any other half is escaped alone. */
    private fun surrogate(k: Int, size: Int): Int {
        val char = chars[k]
        val pair = char.isHighSurrogate() && k + 1 < size && chars[k + 1].isLowSurrogate()
        if (!pair) {
            unicode(char.code)
            return k + 1
        }
        utf8(Character.toCodePoint(char, chars[k + 1]), TRACE_UTF8_FOUR_LEAD, TRACE_UTF8_FOUR_TAILS)
        return k + 2
    }

    /** A backslash, u, and the code unit's four lowercase hexadecimal digits. */
    private fun unicode(code: Int) {
        bytes[count++] = '\\'.code.toByte()
        bytes[count++] = 'u'.code.toByte()
        var shift = (TRACE_LITERAL_HEX_DIGITS - 1) * TRACE_LITERAL_HEX_BITS
        while (shift >= 0) {
            bytes[count++] = TRACE_LITERAL_HEX[(code shr shift) and TRACE_LITERAL_HEX_MASK]
            shift -= TRACE_LITERAL_HEX_BITS
        }
    }

    /** [code] as one [lead] byte carrying its top bits, then [tails] continuation bytes of six bits each. */
    private fun utf8(code: Int, lead: Int, tails: Int) {
        var shift = tails * TRACE_UTF8_PAYLOAD_BITS
        bytes[count++] = (lead or (code shr shift)).toByte()
        while (shift > 0) {
            shift -= TRACE_UTF8_PAYLOAD_BITS
            bytes[count++] = (TRACE_UTF8_CONTINUATION or ((code shr shift) and TRACE_UTF8_PAYLOAD_MASK)).toByte()
        }
    }
}

// why: 1K chars are copied out of the text at a time, never an array the size of a body literal, and a cut lies within
// one block of the place its block started, so a chunk's end re-measures at most that much text.
internal const val TRACE_LITERAL_BLOCK_CHARS: Int = 1024

// why: what a char's spelling is when it is neither of the two below, the letter after a backslash, is never 0 or 'u'.
private const val SPELLED_AS_ITSELF: Byte = 0

// why: a control char with no short escape is written \u00XX.
private const val SPELLED_IN_HEX: Byte = 'u'.code.toByte()

/** How JSON spells each ASCII char: as itself, in hex, or as a backslash and this letter. */
private val TRACE_ASCII_SPELLINGS = ByteArray(UTF8_ONE_BYTE_LIMIT) { code ->
    when (code.toChar()) {
        '"' -> '"'.code.toByte()
        '\\' -> '\\'.code.toByte()
        '\n' -> 'n'.code.toByte()
        '\r' -> 'r'.code.toByte()
        '\t' -> 't'.code.toByte()
        '\b' -> 'b'.code.toByte()
        '\u000c' -> 'f'.code.toByte()
        in '\u0000'..'\u001f' -> SPELLED_IN_HEX
        else -> SPELLED_AS_ITSELF
    }
}

// why: JSON writers here have always escaped with lowercase hexadecimal digits.
private val TRACE_LITERAL_HEX = "0123456789abcdef".encodeToByteArray()

// why: RFC 8259 encodes one UTF-16 code unit as four hexadecimal digits.
private const val TRACE_LITERAL_HEX_DIGITS = 4

// why: one hexadecimal digit carries four bits.
private const val TRACE_LITERAL_HEX_BITS = 4

// why: the low four bits of a code unit are its last hexadecimal digit.
private const val TRACE_LITERAL_HEX_MASK = 0xf

// why: a UTF-8 continuation byte is 10 followed by six payload bits.
private const val TRACE_UTF8_CONTINUATION = 0x80

// why: each UTF-8 continuation byte carries six bits of the code point.
private const val TRACE_UTF8_PAYLOAD_BITS = 6

// why: the low six bits of a code point, one continuation byte's payload.
private const val TRACE_UTF8_PAYLOAD_MASK = 0x3f

// why: 110 opens a two-byte UTF-8 sequence.
private const val TRACE_UTF8_TWO_LEAD = 0xc0

// why: 1110 opens a three-byte UTF-8 sequence.
private const val TRACE_UTF8_THREE_LEAD = 0xe0

// why: 11110 opens a four-byte UTF-8 sequence, a code point beyond U+FFFF.
private const val TRACE_UTF8_FOUR_LEAD = 0xf0

// why: a four-byte UTF-8 sequence has three continuation bytes after its lead.
private const val TRACE_UTF8_FOUR_TAILS = 3

// why: a Unicode escape is a backslash, u, and four hexadecimal digits.
internal const val UNICODE_ESCAPE_BYTES = 6

// why: a UTF-16 surrogate pair is one code point beyond U+FFFF, four bytes in UTF-8.
private const val UTF8_PAIR_BYTES = 4

// why: UTF-8 encodes code units below 0x80 in one byte.
private const val UTF8_ONE_BYTE_LIMIT = 0x80

// why: UTF-8 encodes code units below 0x800 in two bytes.
private const val UTF8_TWO_BYTE_LIMIT = 0x800

// why: every other code unit of the Basic Multilingual Plane is three bytes in UTF-8.
private const val UTF8_THREE_BYTES = 3
