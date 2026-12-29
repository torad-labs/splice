// NEW: preserves exact completed callback evidence when interrupted execution cannot be resumed.
package splice.codemode.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.util.JsonWire
import splice.upstream.codemode.CodeModeLimits
import splice.upstream.codemode.CodeModeResult
import java.math.BigDecimal
import java.math.RoundingMode

internal object CodeModeInterruption {
    /** The evidence rides upstream as the outer call's own output, so only [budgetChars] (the
     *  upstream output ceiling) bounds it — never the worker's text frame, which it never crosses.
     *  Grading it against the frame limit poisoned every record whose accumulated results passed
     *  64 KiB (five Reads on 2026-09-07: 47 identical failures over 80 minutes, since the same
     *  request kept resolving to the same poisoned record). When the evidence outgrows the budget,
     *  its texts (the reason, the script's own output and error, each result) are cut to one common
     *  length behind a marker, the longest whose JSON fits: the model still learns which calls ran and
     *  what they returned first. Only when the calls alone outgrow it are the last ones left out, and counted. */
    fun output(record: CodeModeRecord, detail: String, budgetChars: Int): String {
        val unresolved = record.progress.pending.filter { it.clientId !in record.results }
        val evidence = Evidence(record, detail, unresolved)
        val calls = record.results.size + unresolved.size
        val whole = evidence.render(Int.MAX_VALUE, calls)
        if (whole.length <= budgetChars) return whole
        val listed = largest(calls) { evidence.render(0, it).length <= budgetChars }
        val share = if (listed < calls) 0 else largest(budgetChars) { evidence.render(it, calls).length <= budgetChars }
        return evidence.render(share, listed)
    }

    /** The largest count up to [limit] that [fits], where every count below one that fits does too; else 0. */
    private inline fun largest(limit: Int, fits: (Int) -> Boolean): Int {
        var low = 0
        var high = limit
        while (low < high) {
            val middle = high - (high - low) / 2
            if (fits(middle)) low = middle else high = middle - 1
        }
        return low
    }

    private class Evidence(
        private val record: CodeModeRecord,
        private val detail: String,
        private val unresolved: List<CodeModePending>,
    ) {
        /** Each text cut to [share] characters, and the first [listed] calls: the answered ones, then the rest. */
        fun render(share: Int, listed: Int): String {
            val answered = minOf(listed, record.results.size)
            val open = listed - answered
            return buildJsonObject {
                put("status", "interrupted")
                put("sourceRerun", false)
                put("detail", bounded(detail, share))
                record.progress.output?.let { put("scriptOutput", bounded(it, share)) }
                record.progress.completionError?.let { put("scriptError", bounded(it, share)) }
                putJsonArray("results") {
                    record.results.entries.take(answered).forEach { (id, result) -> add(answer(id, result, share)) }
                }
                putJsonArray("unresolved") { unresolved.take(open).forEach { add(waiting(it)) } }
                if (answered < record.results.size) put("resultsOmitted", record.results.size - answered)
                if (open < unresolved.size) put("unresolvedOmitted", unresolved.size - open)
            }.let(JsonWire::string)
        }

        private fun answer(id: String, result: CodeModeResult, share: Int): JsonObject = buildJsonObject {
            put("id", id)
            put("output", bounded(result.output, share))
            put("isError", result.isError)
        }

        private fun waiting(pending: CodeModePending): JsonObject = buildJsonObject {
            put("id", pending.clientId)
            put("name", pending.name)
            put("status", if (pending.exposed) "result unavailable" else "not scheduled")
        }

        /** [text] cut to [share] characters, never inside a surrogate pair. One the marker would not shorten stays. */
        private fun bounded(text: String, share: Int): String {
            if (text.length - MARKER_RESERVE <= share) return text
            val pair = share > 0 && text[share - 1].isHighSurrogate() && text[share].isLowSurrogate()
            val end = if (pair) share - 1 else share
            return text.take(end) + " [truncated ${text.length - end} chars]"
        }
    }

    // why: " [truncated N chars]" with any Int for N is at most 29 characters, so cutting this many always shortens.
    private const val MARKER_RESERVE = 40
}

/** V4-388: codex-rs core/src/tools/code_mode/output.rs and mod.rs handle_runtime_response, ported: the
 *  exec output a code_mode_only model is trained to read. codex sends a header item
 *  "{status}\nWall time {s:.1} seconds\nOutput:\n", the script's text items, and on a failure a last item
 *  "Script error:\n{error}"; splice's output is one string, so the items are joined in that order. */
internal object CodeModeExecOutput {
    /** format_script_status: a script that returned or called exit(). */
    fun completed(output: String, wallMillis: Long, budgetChars: Int): String =
        frame("Script completed", wallMillis, output, null, budgetChars)

    /** A script that threw: what it logged first, then codex's "Script error:" item. */
    fun failed(output: String, error: String, wallMillis: Long, budgetChars: Int): String =
        frame("Script failed", wallMillis, output, error, budgetChars)

    /** A script splice ended without rerunning it (new client content, no worker free). Its evidence is
     *  JSON budgeted whole against the upstream ceiling ([CodeModeInterruption]), never cut here, so
     *  the header's length comes out of that budget instead. */
    fun terminated(record: CodeModeRecord, detail: String, wallMillis: Long, budgetChars: Int): String {
        val header = header("Script terminated", wallMillis)
        return header + CodeModeInterruption.output(record, detail, budgetChars - header.length)
    }

    private fun header(status: String, wallMillis: Long): String {
        // codex rounds to tenths half-up ((s * 10).round() / 10); a decimal at millisecond scale does it exactly.
        val seconds = BigDecimal.valueOf(wallMillis.coerceAtLeast(0), MILLI_SCALE).setScale(1, RoundingMode.HALF_UP)
        return "$status\nWall time ${seconds.toPlainString()} seconds\nOutput:\n"
    }

    /** The raw output already passed the worker's text limit; the framed text rides upstream as the outer
     *  call's output, so only [budgetChars] (the upstream ceiling) bounds it, as for an interruption. The
     *  error keeps a bounded share and the output takes what is left. */
    private fun frame(status: String, wallMillis: Long, output: String, error: String?, budgetChars: Int): String {
        val header = header(status, wallMillis)
        val tail = error?.let {
            val separator = if (output.isEmpty()) "" else "\n"
            "${separator}Script error:\n${CodeModeLimits.boundedText(it, ERROR_SHARE_CHARS)}"
        }.orEmpty()
        val room = (budgetChars - header.length - tail.length).coerceAtLeast(0)
        return header + CodeModeLimits.boundedText(output, room) + tail
    }
}

// why: a millisecond count read as seconds is that count at three decimal places.
private const val MILLI_SCALE: Int = 3

// why: an error is a reason, not evidence; a quarter of the worker's 64 KiB text frame keeps a long one.
private const val ERROR_SHARE_CHARS: Int = 16_384
