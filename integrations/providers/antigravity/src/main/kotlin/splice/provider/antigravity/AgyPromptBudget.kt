// Shared prompt budget and safe text-slicing helpers for Antigravity (`agy acp`), which hard-clips its wrapped
// `<USER_REQUEST>` envelope at 192,000 UTF-8 bytes without returning an error.
package splice.provider.antigravity

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

/** The sole ACP method literal for sending a prompt, guarded by `kt-agy-prompt-single-author`. */
internal const val SESSION_PROMPT_METHOD: String = "session/prompt"

/** Prefix emitted when an ACP prompt exceeds [AgyPromptBudget.limitBytes] after admission. */
public const val AGY_PROMPT_TOO_LONG_PREFIX: String = "Gemini prompt is too long"

/** Prefix emitted by [AgySession.model] when the requested model is absent from agy's roster. */
public const val AGY_NO_MODEL_PREFIX: String = "agy offers no model "

/** Exact failure message emitted when agy ends a prompt with `stopReason = "refusal"`. */
public const val AGY_PROMPT_REFUSED_MSG: String = "agy prompt refused"

/** Measures the UTF-8 byte budget left for ACP text blocks inside agy's 192,000-byte user envelope. */
internal class AgyPromptBudget(
    cwd: String = "",
    addDirs: List<String> = emptyList(),
) {
    /** Maximum UTF-8 bytes across joined ACP text blocks before agy clips `<USER_REQUEST>`. */
    val limitBytes: Long = computeLimit(cwd, addDirs)

    /** Exact UTF-8 bytes that agy joins into `<USER_REQUEST>` for [content] and optional [prefixText]. */
    fun measureTextBytes(
        content: JsonElement,
        prefixText: String? = null,
        acceptsImages: Boolean = false,
    ): Long {
        val textBlocks = PromptBlocks(acceptsImages).of(content, prefixText)
            .map { it.jsonObject }
            .filter { JsonScalars.str(it, "type") == "text" }
        val sum = textBlocks.sumOf { block ->
            JsonScalars.str(block, "text").orEmpty().encodeToByteArray().size.toLong()
        }
        return sum + (textBlocks.size - 1).coerceAtLeast(0)
    }

    /** Slices [text] at [maxChars] UTF-16 code units without splitting a surrogate pair, appending [marker] if cut. */
    fun sliceChars(text: String, maxChars: Int, marker: String = TRUNCATED_MARKER): String {
        if (text.length <= maxChars) return text
        var end = maxChars.coerceAtLeast(0)
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end -= 1
        }
        return text.substring(0, end) + marker
    }

    /** One earlier tool call as a handoff tells it, its arguments cut to [MAX_TOOL_INPUT_CHARS]. */
    fun toolCallLine(name: String, input: JsonObject?): String =
        "[Tool $name: ${sliceChars(input?.let(JsonWire::string) ?: "{}", MAX_TOOL_INPUT_CHARS)}]"

    /** Slices [text] so the returned string (including [marker] when cut) is at most [maxBytes] UTF-8 bytes. */
    fun clipUtf8(text: String, maxBytes: Int, marker: String = TRUNCATED_MARKER): String {
        val encoded = text.encodeToByteArray()
        if (encoded.size <= maxBytes) return text
        val markerBytes = marker.encodeToByteArray().size
        if (maxBytes <= markerBytes) return ""
        val targetBytes = maxBytes - markerBytes
        var usedBytes = 0
        var idx = 0
        while (idx < text.length) {
            val codePoint = Character.codePointAt(text, idx)
            val charCount = Character.charCount(codePoint)
            val cpBytes = utf8LengthOf(codePoint)
            if (usedBytes + cpBytes > targetBytes) break
            usedBytes += cpBytes
            idx += charCount
        }
        return text.substring(0, idx) + marker
    }

    private fun computeLimit(cwd: String, addDirs: List<String>): Long {
        val cwdBytes = cwd.encodeToByteArray().size.toLong()
        val extraCwd = (cwdBytes * CWD_OCCURRENCES - BASELINE_WORKSPACE_BYTES).coerceAtLeast(0L)
        val extraDirs = addDirs.sumOf { it.encodeToByteArray().size.toLong() + WORKSPACE_LINE_BYTES }
        return (AGY_WRAPPED_USER_BYTES - BASE_ENVELOPE_RESERVE_BYTES - extraCwd - extraDirs)
            .coerceAtLeast(MIN_PROMPT_BYTES)
    }

    private fun utf8LengthOf(codePoint: Int): Int = when {
        codePoint <= ONE_BYTE_MAX -> 1
        codePoint <= TWO_BYTE_MAX -> 2
        codePoint <= THREE_BYTE_MAX -> UTF8_THREE_BYTES
        else -> UTF8_FOUR_BYTES
    }
}

private const val TRUNCATED_MARKER = "… [truncated]"

// why: bounds one earlier tool call's arguments so a large Write/Edit does not consume the 192 KB handoff.
private const val MAX_TOOL_INPUT_CHARS = 4_000

// why: agy clips its wrapped USER_REQUEST at 192,000 UTF-8 bytes.
private const val AGY_WRAPPED_USER_BYTES = 192_000L

// why: reserves 1 KiB for agy's USER_REQUEST/STEP tags, OS/shell metadata, and baseline scratch workspace paths.
private const val BASE_ENVELOPE_RESERVE_BYTES = 1_024L

// why: baseline scratch path bytes (2x ~40-byte /tmp/splice-agy-* paths) already covered by BASE_ENVELOPE_RESERVE_BYTES.
private const val BASELINE_WORKSPACE_BYTES = 80L

// why: agy prints cwd twice in user_information (Active Workspaces and Command Working Directory).
private const val CWD_OCCURRENCES = 2L

// why: "- " prefix and newline around each additional workspace directory in user_information.
private const val WORKSPACE_LINE_BYTES = 4L

// why: floor ensuring absurdly long add-dir lists never produce a non-positive prompt budget.
private const val MIN_PROMPT_BYTES = 16_384L

// why: UTF-8 1-byte codepoint upper bound (U+007F).
private const val ONE_BYTE_MAX = 0x7F

// why: UTF-8 2-byte codepoint upper bound (U+07FF).
private const val TWO_BYTE_MAX = 0x7FF

// why: UTF-8 3-byte codepoint upper bound (U+FFFF).
private const val THREE_BYTE_MAX = 0xFFFF

// why: UTF-8 byte width for the rest of the Basic Multilingual Plane (U+0800..U+FFFF).
private const val UTF8_THREE_BYTES = 3

// why: UTF-8 byte width for supplementary Astral codepoints (U+10000..U+10FFFF).
private const val UTF8_FOUR_BYTES = 4
