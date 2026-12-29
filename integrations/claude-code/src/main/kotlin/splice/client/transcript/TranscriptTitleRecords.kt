// NEW: Nov 28, 2026 — extracts transcript title/summary metadata records (custom-title, agent-name, ai-title, summary)
// from a bounded byte slice so TranscriptTitle stays small and focused on windowing and caching.
package splice.client.transcript

import splice.core.util.JsonScalars

// why: a session title is a card heading, not a full prompt (TranscriptMetadata's own limit is a different, longer text).
internal const val SESSION_TITLE_CHARS: Int = 80

/** Priority order for transcript-derived titles, lowest to highest: first prompt < summary < ai-title < agent-name < custom-title. */
internal enum class TitleSource {
    PROMPT,
    SUMMARY,
    AI_TITLE,
    AGENT_NAME,
    CUSTOM_TITLE,
}

internal data class PickedTitle(val source: TitleSource, val text: String)

internal class TranscriptTitleRecords(
    private val parser: TranscriptLineParser,
    private val redaction: TranscriptRedaction,
) {
    private val kinds = listOf(
        Kind("custom-title", "customTitle", TitleSource.CUSTOM_TITLE),
        Kind("agent-name", "agentName", TitleSource.AGENT_NAME),
        Kind("ai-title", "aiTitle", TitleSource.AI_TITLE),
        Kind("summary", "summary", TitleSource.SUMMARY),
    )

    /** Walks lines backwards so the newest record of each kind wins; higher priority source beats lower. */
    fun metadataIn(bytes: ByteArray): PickedTitle? {
        if (bytes.isEmpty()) return null
        val lines = bytes.toString(Charsets.UTF_8).lines()
        var best: PickedTitle? = null
        for (i in lines.lastIndex downTo 0) {
            val candidate = parseLine(lines[i])
            if (candidate != null && beats(candidate, best)) {
                best = candidate
                if (best.source == TitleSource.CUSTOM_TITLE) break
            }
        }
        return best
    }

    private fun beats(candidate: PickedTitle, best: PickedTitle?): Boolean =
        best == null || candidate.source > best.source

    fun prefer(newer: PickedTitle?, older: PickedTitle?): PickedTitle? = when {
        newer == null -> older
        older == null -> newer
        newer.source >= older.source -> newer
        else -> older
    }

    fun line(text: String): String? {
        val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        if (first.length <= SESSION_TITLE_CHARS) return first
        return redaction.cut(first, SESSION_TITLE_CHARS - 1).trimEnd() + "…"
    }

    private fun parseLine(raw: String): PickedTitle? {
        if (kinds.none { raw.contains(it.marker) }) return null
        val obj = parser.parse(raw.toByteArray(Charsets.UTF_8)) ?: return null
        val kind = kinds.firstOrNull { JsonScalars.str(obj, "type") == it.type }
        val clean = kind?.let { JsonScalars.str(obj, it.field) }
            ?.takeIf(String::isNotBlank)
            ?.let(redaction::shown)
            ?.let(::line)
        return if (kind != null && clean != null) PickedTitle(kind.source, clean) else null
    }

    private data class Kind(val type: String, val field: String, val source: TitleSource) {
        val marker: String = "\"$type\""
    }
}
