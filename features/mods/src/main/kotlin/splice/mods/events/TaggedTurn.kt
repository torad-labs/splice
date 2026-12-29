package splice.mods.events

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.perf.OutcomeTag
import splice.core.perf.OutcomeTags
import splice.core.turn.ObservedRequest
import splice.core.turn.ObservedResponse
import splice.core.turn.ObservedToolCall
import splice.core.turn.ObservedTurnEnd
import splice.core.turn.TransportObservation
import splice.core.turn.TurnObservation
import java.util.UUID

/** No frame subscription, session labels, tool names, tool IDs or client model aliases on this surface. */
internal class TaggedTurn(
    private val ordinary: TurnObservation,
    private val grant: TagGrant,
) : TurnObservation by ordinary, TransportObservation {
    private val turn = UUID.randomUUID().toString()
    private data class Round(val id: String, val number: Int, val model: String)

    @Volatile private var round: Round? = null

    override val wantsRequests: Boolean get() = grant.tags != null || ordinary.wantsRequests

    override fun requestSent(facts: ObservedRequest) {
        ordinary.requestSent(facts)
        if (grant.tags == null) return
        val model = facts.model.takeIf(grant.models::contains) ?: "other"
        val sent = Round(UUID.randomUUID().toString(), facts.round, model)
        round = sent
        emit("request", facts.atEpochMs, sent) {}
    }

    override fun attempted(attempt: Long, transport: String, atEpochMs: Long) {
        emit("attempt", atEpochMs, round ?: return) {
            put("attempt", attempt)
            put("transport", transport)
        }
    }

    override fun responseReceived(facts: ObservedResponse) {
        ordinary.responseReceived(facts)
        emit("response", facts.atEpochMs, round ?: return) {
            put("attempt", facts.attempt)
            put("status", facts.status)
        }
    }

    override fun toolCall(facts: ObservedToolCall) {
        ordinary.toolCall(facts)
        emit("tool_requested", facts.atEpochMs, round ?: return) {
            put("tool", category(facts.name))
        }
    }

    override fun completed(facts: ObservedTurnEnd) {
        ordinary.completed(facts)
        if (round == null) return
        emit("turn_complete", facts.atEpochMs, null) {
            put("outcome", outcome(facts.outcome))
            putJsonObject("usage") {
                put("input", facts.usage.input)
                put("output", facts.usage.output)
                put("cacheRead", facts.usage.cacheRead)
                put("cacheWrite", facts.usage.cacheCreation)
            }
        }
    }

    private fun category(name: String): String = when (name) {
        "Read" -> "read"
        "Edit", "Write", "NotebookEdit" -> "write"
        "Bash" -> "shell"
        "Grep", "Glob", "WebSearch" -> "search"
        else -> if (name.startsWith("mcp__")) "mcp" else "other"
    }

    private fun outcome(value: String): String = when {
        value == OutcomeTag.OK.wire -> "ok"
        OutcomeTags.isStopped(value) -> "stopped"
        value == OutcomeTag.EMPTY_MESSAGE.wire || value == OutcomeTag.EMPTY_MODEL.wire ||
            value == OutcomeTag.EMPTY_COMPACT.wire -> "empty"
        else -> "error"
    }

    private inline fun emit(kind: String, at: Long, request: Round?, extra: JsonObjectBuilder.() -> Unit) {
        val tags = grant.tags ?: return
        grant.send(
            buildJsonObject {
                tags.forEach { (key, value) -> put(key, value) }
                put("event_id", UUID.randomUUID().toString())
                put("turn_id", turn)
                put("kind", kind)
                put("timestamp_ms", at)
                if (request != null) {
                    put("request_id", request.id)
                    put("round", request.number)
                    put("model", request.model)
                }
                extra()
            },
        )
    }
}
