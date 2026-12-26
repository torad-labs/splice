package splice.dialect.responses.reasoning

import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.add
import splice.core.reasoning.ReasoningReplay
import splice.core.util.JsonScalars
import splice.core.wire.RedactedThinkingBlock
import splice.dialect.responses.request.ReasoningHandoff

/** One request can see the same reasoning item through server history, parallel calls and legacy replay. */
internal class ResponsesReasoningInject(val handoff: ReasoningHandoff) {
    private val injectedIds = mutableSetOf<String>()

    fun appendRedactedThinking(sink: JsonArrayBuilder, block: RedactedThinkingBlock) {
        if (!handoff.replay.v) return
        for (envelope in ReasoningReplay.splitReasoningEnvelopes(block.data)) {
            append(sink, envelope)
        }
    }

    fun appendCached(sink: JsonArrayBuilder, callId: String) {
        handoff.lookup(callId)?.forEach { append(sink, it) }
    }

    fun append(sink: JsonArrayBuilder, envelope: String) {
        val item = handoff.decode(envelope) ?: return
        val id = JsonScalars.str(item["id"])
        if (id == null || injectedIds.add(id)) sink.add(item)
    }
}
