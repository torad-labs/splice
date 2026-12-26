package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.dialect.responses.reasoning.InjectPriorReasoning
import splice.dialect.responses.reasoning.ReasoningEnvelopeDecoder
import splice.dialect.responses.reasoning.ReasoningHistoryAlias
import splice.dialect.responses.reasoning.ReasoningHistoryLookup
import splice.dialect.responses.reasoning.ReasoningLookup
import splice.dialect.responses.reasoning.ReasoningResultProofLookup
import splice.dialect.responses.reasoning.RequestEncryptedReasoning
import splice.upstream.ToolSearchPolicy

internal data class BuiltRequest(val req: JsonObject, val meta: TurnMeta, val toolSearch: ToolSearchPolicy? = null)

/** The client's model id and the upstream model it routes to. */
internal data class ModelIds(
    public val original: String,
    public val upstream: String,
)

/** The reasoning the request asks for: the configured effort and summary, and whether it is shown. */
internal data class RequestedReasoning(
    public val effort: String?,
    public val summary: String?,
    public val display: ReasoningDisplay,
)

/** Result evidence is kept separate by the history role it is allowed to validate. */
internal data class ResultProofLookups(
    public val reasoning: ReasoningResultProofLookup = ReasoningResultProofLookup { emptyMap() },
    /** Native phase provenance can retain evidence independently of reasoning admission. */
    public val nativePhase: ReasoningResultProofLookup = reasoning,
)

/** How prior reasoning rides into this request and how the opaque handle comes back out. */
internal data class ReasoningHandoff(
    /** Replay prior reasoning from server history or legacy redacted_thinking envelopes. */
    public val replay: InjectPriorReasoning,
    /** Ask for encrypted output, independently of what this turn replays. */
    public val includeEncrypted: RequestEncryptedReasoning = RequestEncryptedReasoning(true),
    /** Decodes a redacted_thinking envelope back into a Responses reasoning input item. */
    public val decode: ReasoningEnvelopeDecoder,
    /** RC-3 (reasoning-cache 2026-07-24): the gateway-held cache lookup — tool_use id → the
     *  ordered envelopes of the turn that emitted it. Null = miss = today's behavior exactly.
     *  Wired by the provider; the default keeps unwired builds byte-identical. */
    public val lookup: ReasoningLookup = ReasoningLookup { null },
    /** Server-owned history positions; legacy tool lookups remain available for older saved conversations. */
    public val history: ReasoningHistoryLookup = ReasoningHistoryLookup { emptyMap() },
    /** Verified legacy positions acquire stable indexes together after the request history walk finishes. */
    public val historyAlias: ReasoningHistoryAlias = ReasoningHistoryAlias { _ -> },
    public val resultProofs: ResultProofLookups = ResultProofLookups(),
)

/** Request settings only. Each walk owns its history position and replay sets. */
internal data class BuildOptions(
    public val compact: Boolean,
    public val models: ModelIds,
    public val reasoning: RequestedReasoning,
    public val handoff: ReasoningHandoff,
    public val sessionId: String? = null,
    public val agentId: String? = null,
    /** The provider's tool-surface capability latch, read at build time. False = the backend
     *  rejected the shape on this daemon lifetime; build the full status-quo request. */
    public val toolSurfaceOpen: Boolean = true,
)
