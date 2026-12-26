// NEW: agy-desktop-parity-2 (docs/specs/desktop-antigravity.md, decision 5). Reads a session's Claude transcript
// when a live session switches to Gemini and formats the lossy handoff summary (user messages, assistant text, and
// tool call names/inputs — never thinking, tool results, sidechain, or meta lines) for the first prompt to agy.
package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Pre-switch transcript turns ready to be sized against the active prompt's [AgyPromptBudget]. */
internal data class PreparedHandoff(
    val transcriptFile: Path,
    val entries: List<String>,
    val firstIsSummary: Boolean = false,
) {
    /** Formats as many recent pre-switch turns as fit within [maxBytes] UTF-8 bytes, dropping oldest turns first so
     *  the user's live prompt after the handoff is never clipped by agy's 192,000-byte limit. */
    fun render(maxBytes: Long): String? {
        if (entries.isEmpty() || maxBytes <= 0L) return null
        val full = HANDOFF_HEADER + entries.joinToString("\n\n")
        if (full.encodeToByteArray().size <= maxBytes) return full
        val omittedNote = "[Earlier pre-switch turns omitted to fit Antigravity's 192 KB prompt limit; " +
            "full transcript: $transcriptFile]\n\n"
        val summary = if (firstIsSummary && entries.size >= 2) entries.first() + "\n\n" else ""
        return newestThatFit(HANDOFF_HEADER + summary + omittedNote, maxBytes)
            ?: newestThatFit(HANDOFF_HEADER + omittedNote, maxBytes)
            ?: AgyPromptBudget().clipUtf8(HANDOFF_HEADER + omittedNote + entries.last(), maxBytes.toInt())
                .takeIf(String::isNotEmpty)
    }

    /** [opening] and as many of the newest entries after the first as fit; null when none does. */
    private fun newestThatFit(opening: String, maxBytes: Long): String? {
        var low = 1
        var high = entries.size - 1
        var best: String? = null
        while (low <= high) {
            val from = (low + high) ushr 1
            val candidate = opening + entries.drop(from).joinToString("\n\n")
            if (candidate.encodeToByteArray().size <= maxBytes) {
                best = candidate
                high = from - 1
            } else {
                low = from + 1
            }
        }
        return best
    }
}

/** Builds a clean conversation handoff from Claude Code's JSONL transcript for a mid-session switch to Gemini. */
internal class LiveHandoff {
    private val budget = AgyPromptBudget()

    /** Reads [transcriptFile] and formats turns agy has not seen yet, bounded to [maxBytes] UTF-8 bytes. */
    fun of(
        transcriptFile: Path,
        agyResumed: Boolean,
        maxBytes: Long = AgyPromptBudget().limitBytes,
    ): String? = prepare(transcriptFile, agyResumed)?.render(maxBytes)

    /** Captures pre-switch turns from [transcriptFile] before the next user message is appended to the transcript. */
    fun prepare(transcriptFile: Path, agyResumed: Boolean): PreparedHandoff? {
        val rawLines = readLinesOrEmpty(transcriptFile)
        val parsed = afterLastCompaction(rawLines.mapNotNull { JsonScalars.objectOrNull(Json, it) })
            .filter { !isSkipped(it) }
        val relevant = if (agyResumed) afterLastGeminiTurn(parsed) else parsed
        val entries = relevant.mapNotNull(::formatLine)
        val hasSummary = entries.firstOrNull()?.startsWith(SUMMARY_ENTRY_PREFIX) == true
        return entries.takeIf { it.isNotEmpty() }?.let { PreparedHandoff(transcriptFile, it, hasSummary) }
    }

    private fun readLinesOrEmpty(path: Path): List<String> =
        if (!Files.isRegularFile(path)) {
            emptyList()
        } else {
            try {
                Files.readAllLines(path)
            } catch (failure: IOException) {
                HandledFailures.record("antigravity.live_handoff.read_transcript", failure)
                emptyList()
            }
        }

    private fun afterLastCompaction(lines: List<JsonObject>): List<JsonObject> {
        val boundary = lines.indexOfLast { line ->
            JsonScalars.str(line, "type") == "system" && JsonScalars.str(line, "subtype") == "compact_boundary"
        }
        if (boundary < 0) return lines
        val after = lines.drop(boundary + 1)
        val preservedIds = preservedUuids(lines[boundary])
        if (preservedIds.isEmpty()) return after
        val preserved = lines.subList(0, boundary).filter { JsonScalars.str(it, "uuid") in preservedIds }
        val summaryIdx = after.indexOfFirst { JsonScalars.str(it, "isCompactSummary") == "true" }
        return if (summaryIdx >= 0) {
            after.subList(0, summaryIdx + 1) + preserved + after.subList(summaryIdx + 1, after.size)
        } else {
            preserved + after
        }
    }

    private fun preservedUuids(boundaryLine: JsonObject): Set<String> {
        val meta = boundaryLine["compactMetadata"] as? JsonObject ?: return emptySet()
        val preserved = meta["preservedMessages"] as? JsonObject ?: return emptySet()
        val uuids = preserved["uuids"] as? JsonArray ?: return emptySet()
        return uuids.mapNotNull(JsonScalars::str).toSet()
    }

    private fun isSkipped(line: JsonObject): Boolean =
        JsonScalars.str(line, "isSidechain") == "true" || JsonScalars.str(line, "isMeta") == "true"

    private fun afterLastGeminiTurn(lines: List<JsonObject>): List<JsonObject> {
        val lastGemini = lines.indexOfLast { line ->
            JsonScalars.str(line, "type") == "assistant" &&
                JsonScalars.str(line["message"] as? JsonObject, "model").orEmpty().startsWith(ANTIGRAVITY_MODEL_PREFIX)
        }
        return if (lastGemini < 0) lines else lines.drop(lastGemini + 1)
    }

    private fun formatLine(line: JsonObject): String? {
        val message = line["message"] as? JsonObject ?: return null
        return when (JsonScalars.str(line, "type")) {
            "user" -> formatUser(message["content"])
            "assistant" -> formatAssistant(message["content"] as? JsonArray)
            else -> null
        }
    }

    private fun formatUser(content: kotlinx.serialization.json.JsonElement?): String? {
        val text = when (content) {
            is JsonPrimitive -> JsonScalars.str(content)?.trim().orEmpty()
            is JsonArray -> content.mapNotNull { it as? JsonObject }
                .filter { JsonScalars.str(it, "type") == "text" }
                .mapNotNull { JsonScalars.str(it, "text")?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString("\n")
            is JsonObject, null -> ""
        }
        return text.takeIf(String::isNotEmpty)?.let { "User: $it" }
    }

    private fun formatAssistant(blocks: JsonArray?): String? {
        if (blocks == null) return null
        val parts = blocks.mapNotNull { it as? JsonObject }.mapNotNull { block ->
            when (JsonScalars.str(block, "type")) {
                "text" -> JsonScalars.str(block, "text")?.trim()?.takeIf(String::isNotEmpty)
                "tool_use" -> {
                    val name = JsonScalars.str(block, "name").orEmpty()
                    val input = block["input"] as? JsonObject
                    if (name.isEmpty()) {
                        null
                    } else {
                        val rawInput = input?.let(JsonWire::string) ?: "{}"
                        "[Tool $name: ${budget.sliceChars(rawInput, MAX_TOOL_INPUT_CHARS)}]"
                    }
                }
                else -> null
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")?.let { "Assistant: $it" }
    }
}

private const val HANDOFF_HEADER = "Conversation so far before switching to Gemini:\n\n"
private const val SUMMARY_ENTRY_PREFIX = "User: This session is being continued from a previous conversation"

// why: bounds individual pre-switch tool call JSON arguments so one large Write/Edit does not consume the 192 KB handoff.
private const val MAX_TOOL_INPUT_CHARS = 4_000
