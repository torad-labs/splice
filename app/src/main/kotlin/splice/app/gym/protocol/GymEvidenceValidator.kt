package splice.app.gym.protocol

import kotlinx.serialization.json.Json
import splice.app.gym.GYM_LINE_BYTES
import splice.app.gym.MAX_DATA
import splice.app.gym.MAX_UPSTREAM
import splice.app.gym.gymUuid
import splice.core.turn.GYM_SCHEMA
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

internal sealed class EvidenceLineVerdict {
    data object Accepted : EvidenceLineVerdict()
    data class Terminal(val coverage: String) : EvidenceLineVerdict()
    data class Invalid(val reason: String) : EvidenceLineVerdict()
}

internal sealed class EvidenceEofVerdict {
    data object Complete : EvidenceEofVerdict()
    data object Unsupported : EvidenceEofVerdict()
    data class Incomplete(val coverage: String) : EvidenceEofVerdict()
    data object MissingTerminal : EvidenceEofVerdict()
    data class Failed(val reason: String) : EvidenceEofVerdict()
}

/** One stream, one reader. Failure is sticky: no later terminal can repair an invalid prefix. */
internal class GymEvidenceValidator(
    private val runId: String,
    private val episodeId: String,
    private val producerEpoch: String,
    private val expectUnsupported: Boolean = false,
) {
    private val events = mutableSetOf<String>()
    private val requests = mutableMapOf<String, Progress>()
    private val turns = mutableSetOf<String>()
    private var upstreams = 0L
    private var completions = 0L
    private var lastSeq = 0L
    private var hasSeqGap = false
    private var terminal: String? = null
    private var failure: String? = null

    fun accept(textWithoutLf: String): EvidenceLineVerdict {
        val invalid = failure ?: validateLine(textWithoutLf)
        failure = invalid
        return when {
            invalid != null -> EvidenceLineVerdict.Invalid(invalid)
            terminal != null -> EvidenceLineVerdict.Terminal(checkNotNull(terminal))
            else -> EvidenceLineVerdict.Accepted
        }
    }

    private fun validateLine(text: String): String? = when {
        terminal != null -> "after_terminal"
        '\r' in text || '\n' in text -> "embedded_break"
        JsonWire.byteSize(text) >= GYM_LINE_BYTES -> "record_too_large"
        else -> validate(text)
    }

    fun finishAtEof(): EvidenceEofVerdict {
        failure?.let { return EvidenceEofVerdict.Failed(it) }
        val coverage = terminal ?: return EvidenceEofVerdict.MissingTerminal
        return when {
            expectUnsupported -> EvidenceEofVerdict.Unsupported
            coverage == "complete" -> EvidenceEofVerdict.Complete
            else -> EvidenceEofVerdict.Incomplete(coverage)
        }
    }

    private fun validate(text: String): String? {
        val body = JsonScalars.strictObjectOrNull(Json, text) ?: return "invalid_json"
        val row = EvidenceRecord(body)
        return when {
            !matches(row) -> "invalid_envelope"
            !advance(row) -> "invalid_sequence"
            row.kind == "terminal" -> seal(row)
            expectUnsupported || lastSeq > MAX_DATA -> "unexpected_data"
            !observe(row) -> "invalid_request_event"
            else -> null
        }
    }

    private fun matches(row: EvidenceRecord): Boolean = listOf(
        row.closed(),
        row.text("schema") == GYM_SCHEMA,
        gymUuid.matches(runId) && row.text("run_id") == runId,
        gymUuid.matches(episodeId) && row.text("episode_id") == episodeId,
        gymUuid.matches(producerEpoch) && row.text("producer_epoch") == producerEpoch,
    ).all { it }

    private fun advance(row: EvidenceRecord): Boolean {
        val seq = row.number("seq") ?: return false
        val event = row.text("event_id")
        if (!gymUuid.matches(event) || !events.add(event)) return false
        hasSeqGap = hasSeqGap || seq > lastSeq + 1
        return (seq > lastSeq && seq <= MAX_DATA + 1).also { lastSeq = seq }
    }

    private fun observe(row: EvidenceRecord): Boolean {
        val id = row.text("request_id")
        val binding = row.binding() ?: return false
        if (row.kind == "request") return begin(id, binding) != null
        val seen = activeRequest(id, binding)
        return when {
            seen == null -> false
            row.kind == "upstream" -> send(row, seen)
            row.kind == "turn_complete" && row.validEnd() -> {
                seen.completed = true
                completions++
                true
            }
            else -> false
        }
    }

    private fun begin(id: String, binding: RequestBinding): Progress? {
        if (!gymUuid.matches(id) || id in requests) return null
        if (!turns.add(binding.turn)) return null
        return Progress(binding).also { requests[id] = it }
    }

    private fun activeRequest(id: String, binding: RequestBinding): Progress? {
        // A full queue can drop the start ticket without dropping this request's later events.
        val seen = requests[id] ?: if (hasSeqGap) begin(id, binding) else null
        return seen?.takeIf { it.active(binding) }
    }

    private fun send(row: EvidenceRecord, seen: Progress): Boolean {
        val attempt = row.number("upstream_attempt") ?: return false
        val next = hasSeqGap || attempt == seen.lastAttempt + 1
        val ordered = next && attempt in (seen.lastAttempt + 1)..MAX_UPSTREAM.toLong()
        if (!ordered || !row.validSend()) return false
        seen.lastAttempt = attempt
        upstreams++
        return true
    }

    private fun seal(row: EvidenceRecord): String? {
        val coverage = row.text("coverage")
        val totals = listOf("request_count", "upstream_count", "turn_count").map {
            row.number(it) ?: return "invalid_totals"
        }
        val unexpected = expectUnsupported && coverage != "unsupported"
        if (row.number("last_seq") != lastSeq || unexpected) {
            return "invalid_terminal"
        }
        return if (consistent(coverage, totals)) {
            terminal = coverage
            null
        } else {
            "invalid_totals"
        }
    }

    private fun consistent(coverage: String, totals: List<Long>): Boolean {
        val observed = listOf(requests.size.toLong(), upstreams, completions)
        if (coverage == "lost") return totals.indices.all { totals[it] >= observed[it] }
        if (coverage == "revoked") return true
        return !hasSeqGap && totals == observed && settled(coverage)
    }

    private fun settled(coverage: String): Boolean = when (coverage) {
        "complete" -> completions == requests.size.toLong()
        "interrupted" -> true
        "unsupported" -> lastSeq == 1L
        else -> false
    }

    private class Progress(val binding: RequestBinding) {
        var lastAttempt = 0L
        var completed = false

        fun active(expected: RequestBinding): Boolean = !completed && binding == expected
    }
}
