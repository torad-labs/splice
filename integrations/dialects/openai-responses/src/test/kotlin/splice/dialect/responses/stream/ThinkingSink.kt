// The sequential_cutoff rounds the summary dedup tests share: the recorder of what the client was shown as thinking,
// the context, and a reasoning item delivered as done-events.
package splice.dialect.responses.stream

import kotlinx.serialization.json.JsonObject
import splice.core.index.WireBlockIndex
import splice.core.turn.SharedSummaryParts
import splice.dialect.responses.StreamTurnContext
import splice.dialect.responses.SummaryHandling
import splice.dialect.responses.SummaryRoundScope
import splice.dialect.responses.WatchdogCaps
import splice.dialect.responses.reasoning.EmitEncryptedReasoning
import splice.upstream.TurnSignals
import splice.upstream.sse.WireSink

/** Records thinking text alone. */
internal class ThinkingSink : WireSink {
    val out = mutableListOf<String>()
    private var next = 0
    override suspend fun openText(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openThinking(): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun openTool(id: String, name: String): WireBlockIndex = WireBlockIndex(next++)
    override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) {
        out.add(thinking)
    }

    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
    override suspend fun closeBlock(index: WireBlockIndex) = Unit
    override suspend fun closeAll() = Unit
    override suspend fun addTextBlock(text: String) = Unit
    override suspend fun addRedactedThinking(data: String) = Unit
}

/** A round that dedupes repeated parts against [shared], which is its own unless a test hands one over. */
internal fun cutoffCtx(
    shared: SharedSummaryParts = SharedSummaryParts(),
    scope: SummaryRoundScope = SummaryRoundScope(shared),
) = StreamTurnContext(
    compact = false,
    emitEncryptedReasoning = EmitEncryptedReasoning(false),
    encodeReasoningEnvelope = { "" },
    signals = TurnSignals(
        clientGone = { false },
        watchdogFired = { null },
    ),
    caps = WatchdogCaps(
        streamIdleMs = 180_000,
        upstreamTimeoutMs = 900_000,
    ),
    summary = SummaryHandling(
        dedupeRepeatedParts = true,
        partsShared = shared,
        roundScope = scope,
    ),
)

/** One reasoning item (fresh [id]) delivering [parts] as done-events — the cutoff wire shape. */
internal fun reasoningRoundAt(outputIndex: Int, id: String, vararg parts: String): List<JsonObject> = buildList {
    add(
        ev(
            """{"type":"response.output_item.added","output_index":$outputIndex,""" +
                """"item":{"type":"reasoning","id":"$id"}}""",
        ),
    )
    parts.forEachIndexed { i, p ->
        add(
            ev(
                """{"type":"response.reasoning_summary_text.done","item_id":"$id",""" +
                    """"output_index":$outputIndex,"summary_index":$i,"text":"$p"}""",
            ),
        )
    }
    add(roundCompleted)
}

internal fun reasoningRound(id: String, vararg parts: String): List<JsonObject> =
    reasoningRoundAt(0, id, *parts)
