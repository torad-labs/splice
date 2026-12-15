package splice.core.turn

import splice.core.util.JsonWire

public data class CompactedText(public val text: String, public val modified: Boolean, public val omittedBytes: Int)

/** Whitespace is opt-in. The byte cap includes the omission notice, and counts after whitespace changes. */
public object ToolResultCompactor {
    private const val SHORT_NOTICE = "[… omitted …]"

    // Preserve small spacing changes; only runs of four or more are compacted.
    private const val COLLAPSE_AT = 4

    // The high two bits identify a UTF-8 continuation byte.
    private const val CONTINUATION_MASK = 0xc0

    // A code point cannot start with 10xxxxxx.
    private const val CONTINUATION = 0x80

    public fun compact(text: String, policy: ToolSurfaceRules): CompactedText {
        val normalized = normalize(text, policy)
        val limit = policy.maxToolResultBytes
        if (limit == null) return CompactedText(normalized, normalized != text, 0)
        val bytes = JsonWire.byteSize(normalized).toInt()
        if (bytes <= limit) return CompactedText(normalized, normalized != text, 0)
        return truncate(normalized, bytes, limit)
    }

    /** Keep the original block boundaries, but budget the text as one result with one omission notice. */
    internal fun parts(texts: List<String>, policy: ToolSurfaceRules): List<String> {
        val parts = texts.map { normalize(it, policy) }
        val limit = policy.maxToolResultBytes ?: return parts
        val bytes = parts.sumOf { JsonWire.byteSize(it).toInt() }
        if (bytes <= limit) return parts
        val prefix = buildString {
            for (part in parts) {
                append(part, 0, minOf(part.length, limit + 1 - length))
                if (length > limit) break
            }
        }
        val clipped = truncate(prefix, bytes, limit)
        return distribute(parts, clipped, bytes - clipped.omittedBytes)
    }

    private fun distribute(parts: List<String>, clipped: CompactedText, retained: Int): List<String> {
        var left = retained
        var offset = 0
        return parts.map { part ->
            left -= JsonWire.byteSize(part).toInt()
            when {
                left >= 0 -> part.also { offset += part.length }
                offset < clipped.text.length -> clipped.text.substring(offset).also { offset = clipped.text.length }
                else -> ""
            }
        }
    }

    private fun normalize(text: String, policy: ToolSurfaceRules): String {
        if (!policy.compactToolResults) return text
        val source = text.replace("\r\n", "\n")
        return buildString(source.length) {
            var whitespace = 0
            var newlines = 0
            for ((index, char) in source.withIndex()) {
                when (char) {
                    ' ', '\t' -> whitespace++
                    '\n' -> {
                        if (++newlines <= 2) append(char)
                        whitespace = 0
                    }
                    else -> {
                        if (whitespace >= COLLAPSE_AT) append(' ') else append(source, index - whitespace, index)
                        append(char)
                        whitespace = 0
                        newlines = 0
                    }
                }
            }
        }
    }

    private fun truncate(text: String, bytes: Int, limit: Int): CompactedText {
        val prefix = text.encodeToByteArray(0, minOf(text.length, limit + 1))
        var omitted = bytes - limit
        var kept: Int
        var notice: String
        do {
            notice = "\n[… omitted $omitted bytes …]"
            val budget = limit - JsonWire.byteSize(notice).toInt()
            if (budget < 0) return CompactedText(shortNotice(limit), true, bytes)
            kept = boundary(prefix, budget)
            val previous = omitted
            omitted = bytes - kept
        } while (previous != omitted)
        return CompactedText(prefix.decodeToString(0, kept) + notice, true, omitted)
    }

    private fun shortNotice(limit: Int): String {
        val bytes = SHORT_NOTICE.encodeToByteArray()
        return bytes.decodeToString(0, boundary(bytes, minOf(bytes.size, limit)))
    }

    private fun boundary(bytes: ByteArray, budget: Int): Int {
        var end = budget
        while (end < bytes.size && bytes[end].toInt() and CONTINUATION_MASK == CONTINUATION) end--
        return end
    }
}
