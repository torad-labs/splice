// NEW: V4-174 — how `splice trace` prints: a table of turns (one line each, newest last), one
// turn's records in full (`--turn`), or the raw JSON lines (`--json`, for jq). Labels say what was
// measured. Bodies are printed VERBATIM — they are the point of the trace — and only under
// `--turn`, so the table stays a table.
package splice.head.trace

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.terminal.BOLD
import splice.core.terminal.DIM
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.nio.file.Path
import java.time.Instant

internal class TraceView(private val output: TerminalOutput) {

    /** One line per turn: when, id, session, model, outcome, rounds/attempts, total ms. [knob] is the table the trace
     *  switch of [head] is set in, named when nothing is on disk. */
    fun printTable(head: String, traceDir: Path, read: TraceRead, knob: String): Boolean {
        val where = "$traceDir/$head-YYYY-MM-DD.jsonl"
        output.line(
            "${BOLD}splice trace $head$RESET$DIM: ${read.turns.size} of ${read.onDisk} turn(s) on disk, " +
                "oldest first ($where)$RESET",
        )
        if (read.onDisk == 0) {
            output.line(
                "  ${DIM}no turns traced yet. Trace is on unless $knob sets trace = \"false\" " +
                    "(a change needs a restart).$RESET",
            )
        }
        read.turns.forEach { turn -> output.line("  " + line(turn)) }
        if (read.skippedLines > 0) {
            output.line("  $YELLOW${read.skippedLines} line(s) skipped (not a trace record)$RESET")
        }
        if (read.unavailableRecords > 0) {
            output.line("  $YELLOW${read.unavailableRecords} selected record(s) with unavailable trace bodies$RESET")
        }
        return true
    }

    /** A deliberate delete is not the same as a head that has never traced a turn. */
    fun printDeleted(head: String, json: Boolean): Boolean {
        if (json) {
            output.line(
                buildJsonObject {
                    put("head", head)
                    put("state", TRACE_DELETED_STATE)
                    put("reason", TRACE_DELETED_REASON)
                }.let(JsonWire::string),
            )
        } else {
            output.line("splice trace: $head $TRACE_DELETED_REASON")
        }
        return true
    }

    /** Every record of one turn, in order, bodies verbatim. */
    fun printTurn(head: String, turn: TracedTurn): Boolean {
        output.line("${BOLD}splice trace $head --turn ${turn.id}$RESET$DIM: ${line(turn)}$RESET")
        turn.attempts.forEach { printAttempt(it) }
        val record = turn.turn
        if (record == null) {
            output.line("\n$YELLOW(no turn record yet: the turn has not ended, or its ending was lost)$RESET")
            return true
        }
        val client = record["client"]?.jsonObject
        val answer = record["answer"]?.jsonObject
        val method = JsonScalars.strOrEmpty(client?.get("method"))
        output.line("\n$BOLD── client request$RESET  $method ${JsonScalars.strOrEmpty(client?.get("path"))}")
        printHeaders(client)
        printBody(client, "body")
        val status = JsonScalars.strOrEmpty(answer?.get("status"))
        val stream = JsonScalars.strOrEmpty(answer?.get("stream"))
        output.line("\n$BOLD── answer to the client$RESET  status=$status stream=$stream")
        printBody(answer, "body")
        val outcome = JsonScalars.strOrEmpty(record["outcome"])
        output.line("\n$BOLD── outcome$RESET  $outcome  ${DIM}perf ${record["perf"]}$RESET")
        return true
    }

    /** The records as written, one JSON object per line, in order. */
    fun printJson(turns: List<TracedTurn>): Boolean {
        turns.forEach { turn ->
            turn.attempts.forEach { output.line(it.let(JsonWire::string)) }
            turn.turn?.let { output.line(it.let(JsonWire::string)) }
        }
        return true
    }

    private fun line(turn: TracedTurn): String {
        val ts = Instant.ofEpochMilli(turn.ts)
        val session = turn.session?.take(SESSION_TAG_CHARS) ?: "-"
        val compact = if (turn.compact) " compact" else ""
        return "$ts  ${turn.id}  session=$session  model=${turn.model}$compact  ${ending(turn)}"
    }

    /** The outcome columns: from the turn record when the turn has ended, else what the attempts say. */
    private fun ending(turn: TracedTurn): String {
        val ending = turn.ending
            ?: return "(open)  rounds=${openRounds(turn.attempts)} attempts=${turn.attempts.size}  total=-ms"
        val total = ending.totalMs ?: "-"
        return "${ending.outcome}  rounds=${ending.rounds} attempts=${ending.attempts}  total=${total}ms"
    }

    /** How many rounds [attempts] name, a round sent again counting once; `-` when one of them names none. */
    private fun openRounds(attempts: List<JsonObject>): String {
        val rounds = attempts.map { JsonScalars.str(it, "round") }
        return if (null in rounds) "-" else rounds.distinct().size.toString()
    }

    private fun printAttempt(attempt: JsonObject) {
        val request = attempt["request"]?.jsonObject
        val response = attempt["response"]?.jsonObject
        val transport = JsonScalars.strOrEmpty(attempt["transport"])
        val status = response?.let { JsonScalars.str(it, "status") } ?: "-"
        val ended = JsonScalars.str(attempt, "failure")?.let { "  ${YELLOW}failure: $it$RESET" }.orEmpty()
        output.line(
            "\n$BOLD── upstream attempt ${JsonScalars.strOrEmpty(attempt["attempt"])}$RESET  " +
                "round=${JsonScalars.strOrEmpty(attempt["round"])} $transport status=$status " +
                "${JsonScalars.strOrEmpty(attempt["durationMs"])}ms  ${JsonScalars.strOrEmpty(attempt["url"])}$ended",
        )
        output.line("${DIM}request headers$RESET")
        printHeaders(request)
        output.line("${DIM}request body${encoding(request)}${wholeBody(request)}$RESET")
        printBody(request, "body")
        if (response != null) {
            output.line("${DIM}response headers$RESET")
            printHeaders(response)
            output.line("${DIM}response text$RESET")
            printBody(response, "text")
        }
    }

    private fun encoding(request: JsonObject?): String =
        request?.let { JsonScalars.str(it, "encoding") }?.let { " (sent $it-encoded)" }.orEmpty()

    /** The whole body's length and digest, when the record carries them: a body cut at traceMaxBodyChars still says
     *  which send it was. A record written before they existed prints nothing here. */
    private fun wholeBody(request: JsonObject?): String {
        val chars = request?.let { JsonScalars.str(it, "bodyChars") } ?: return ""
        val sha256 = JsonScalars.str(request, "bodySha256") ?: return ""
        return " ($chars chars, sha256 $sha256)"
    }

    private fun printHeaders(record: JsonObject?) {
        record?.get("headers")?.jsonObject?.forEach { (name, value) ->
            output.line("  $name: ${JsonScalars.strOrEmpty(value)}")
        }
    }

    private fun printBody(record: JsonObject?, key: String) {
        val body = record?.get(key)
        if (body is JsonObject && JsonScalars.str(body, "unavailable") == "true") {
            output.line("$YELLOW[trace body unavailable]$RESET")
        } else {
            output.line(JsonScalars.strOrEmpty(body))
        }
        if (record != null && JsonScalars.str(record, "truncated") == "true") {
            output.line("$YELLOW[truncated at traceMaxBodyChars]$RESET")
        }
    }
}
