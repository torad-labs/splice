// NEW: V4-160 — the transcript text as a page shows it, moved verbatim out of TranscriptReader.kt
// (concentration, 2026-09-18).
package splice.client.transcript

/** Text kept per message. A tool result can be megabytes; the text says where it was cut. */
private const val MAX_TEXT_CHARS = 64 shl 10

// why: what a credential shape's \s matches. No shape's secret part holds one, so a clip that reaches the next of them
// holds every secret the cut falls in whole.
private const val SECRET_ENDS = " \t\n\r\u000b\u000c"

/** Credential shapes only (the doctor report's set, DoctorRedaction): this is the operator's own
 *  conversation, so paths, ids and addresses stay readable and only secrets are masked. */
internal class TranscriptRedaction {
    private val jwt = Regex("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}")
    private val bearer = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val keyValue = Regex(
        "(?i)\\b([a-z0-9_-]*(?:api_?key|token|secret|password|passwd|cookie|credential|authorization)" +
            "[a-z0-9_-]*)(\"?\\s*[=:]\\s*\"?)[^\\s\"',}]{8,}",
    )
    private val providerKey = Regex("\\b(sk|xai|gsk|xoxb|ghp|github_pat)[-_][A-Za-z0-9_-]{16,}")

    /** [value] as a page shows it: redacted, then cut to MAX_TEXT_CHARS. The text past the cut is never redacted, only
     *  the rest of the word the cut falls in, so a credential it would have split is masked and a tool result of
     *  megabytes is not searched to its end. */
    fun shown(value: String): String {
        if (value.length <= MAX_TEXT_CHARS) return text(value)
        val end = value.indexOfAny(SECRET_ENDS.toCharArray(), MAX_TEXT_CHARS).takeIf { it >= 0 } ?: value.length
        val redacted = text(value.take(end))
        val kept = cut(redacted, MAX_TEXT_CHARS)
        val omitted = redacted.length - kept.length + value.length - end
        return if (omitted == 0) kept else "$kept\n… [cut: $omitted more characters]"
    }

    /** The first [max] characters of [text], or one fewer where the last would be half of a character that takes two. */
    fun cut(text: String, max: Int): String {
        val kept = text.take(max)
        return if (kept.length < text.length && kept.last().isHighSurrogate()) kept.dropLast(1) else kept
    }

    fun text(value: String): String = value
        .replace(jwt, "[redacted jwt]")
        .replace(bearer, "Bearer [redacted]")
        .replace(keyValue) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
        .replace(providerKey, "[redacted key]")
}
