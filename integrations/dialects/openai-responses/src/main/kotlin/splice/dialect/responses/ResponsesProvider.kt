package splice.dialect.responses

import splice.core.auth.Credentials
import splice.core.model.OutputCap
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.dialect.responses.admission.ResponsesLeftOut
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.dialect.responses.request.ResponsesOutputSchema
import splice.dialect.responses.request.ResponsesParts
import splice.dialect.responses.stream.FoldConfig
import splice.dialect.responses.usertext.ResponsesPlacements
import splice.dialect.responses.websocket.ResponsesWebSocketPolicy
import splice.dialect.responses.websocket.ResponsesWsSupport
import splice.dialect.responses.websocket.WsExtraHeaders
import splice.upstream.BuiltTurn
import splice.upstream.FoldPolicy
import splice.upstream.ProviderIdentity
import splice.upstream.ProviderTuning
import splice.upstream.ReanchorPolicy
import splice.upstream.RequestAdmission
import splice.upstream.RequestPlacements
import splice.upstream.RequestPlanner
import splice.upstream.RequestRefusal
import splice.upstream.ResponsesRelay
import splice.upstream.StreamTranslator
import splice.upstream.ToolNameShortener
import splice.upstream.TurnSignals
import splice.upstream.WsRoundRunner
import splice.upstream.failure.Replies

public abstract class ResponsesProvider(
    tuning: ProviderTuning,
    private val reasoning: ReasoningSettings,
    protected val quirks: ResponsesQuirks,
    // Reasoning-continuation folding (codex 518n-2). null = the feature is off for this provider —
    // grok/openai-platform pass nothing → pure passthrough. Only CodexProvider declares one, from CodexReplies.
    private val fold: FoldConfig? = null,
    /** Daemon log sink (Main.persistentLogger): writes BOTH stderr and daemon.log, which is what
     *  /mgmt/logs tails. A bare System.err.println reaches stderr ONLY, so its line never appears in
     *  the log endpoint — the failure you most want to read is the one you cannot (wall
     *  kt-no-println, 2026-07-27). Defaults to a no-op so tests need not thread it; the daemon
     *  always injects the real sink. */
    private val log: LogSink = LogSink(DaemonLog::write),
    /** One head's reversible tool aliases, shared between requests and every stream round. */
    private val toolNames: ToolNameShortener = ToolNameShortener(),
    /** This head's reading of its own failures: the Responses standard, and the deviation its own vendor declared
     *  (codex's spent plan window and its policy refusals, xAI's expired token, Muse's soft reset). FINAL, and passed
     *  here by every head: the base hands it to its parts while it is constructed, before a subclass's own property
     *  would be assigned, so an override read here was null and every such head failed to start. */
    final override val replies: Replies = Replies(ResponsesReplies),
) : RequestPlanner,
    ProviderIdentity by tuning,
    // Where splice's own text goes in its requests: the compaction tail, the standing prompt, a capability's text.
    RequestPlacements by ResponsesPlacements() {

    final override val showReasoning: ReasoningDisplay get() = reasoning.now().display
    final override val replayReasoning: Boolean get() = reasoning.now().replay

    final override val upstreamUrl: String = "${tuning.locations.baseUrl}/responses"

    /** A Responses request a client sent goes on to this upstream as it came. Read on first use: the catalog is the
     *  tuning's, which a subclass may not have finished building while this base is constructed. */
    override val responsesRelay: ResponsesRelay by lazy { ResponsesNativeRelay(catalog) }

    private val parts = ResponsesParts(tuning, reasoning, quirks, fold, log, toolNames, replies)
    private val locations = tuning.locations
    private val liteShape = ResponsesLiteShape(quirks)

    /** The headers this provider sends with every request before the ones its config names: the shared SSE accept
     *  header by default. A provider with credential-derived headers (codex's ChatGPT-Account-ID) adds them here. */
    protected open fun providerHeaders(creds: Credentials): Map<String, String> = super.extraHeaders(creds)

    /** Every request's headers, on the HTTP post and the websocket handshake alike: the provider's own, then the
     *  extra headers its config names, laid the way the chat heads lay them (fix 4 of the Oct 27 Responses fixes). */
    override fun extraHeaders(creds: Credentials): Map<String, String> =
        locations.headersOver(providerHeaders(creds), creds)

    /** Per-turn upstream headers beyond the shared Accept set (grok's x-grok-conv-id, codex's
     *  session/thread routing). Empty by default — a header that depends on the turn/session rides
     *  HERE, never on shared state. */
    protected open fun perTurnHeaders(meta: TurnMeta): Map<String, String> = emptyMap()

    private val unknowns = ResponsesLeftOut(quirks)

    final override fun admitRequest(body: AnthropicTurnBody): RequestAdmission {
        val source = body.typed
        val availability = ResponsesDynamicToolChanges.availability(source)
        return RequestAdmission(requestRefusal(body, availability)) { view, compact, sessionId ->
            // Reference snapshots belong to the exact source blocks. An agent id or output cap can change
            // without replacing either list; a rewritten history or catalog must be read on its own.
            val same = view.typed.tools === source.tools && view.typed.messages === source.messages
            buildResponsesTurn(view, compact, sessionId, availability.takeIf { same })
        }
    }

    protected open fun requestRefusal(
        body: AnthropicTurnBody,
        availability: ResponsesDynamicToolChanges.Availability,
    ): RequestRefusal? = ResponsesOutputSchema.refusal(body.typed, body.raw, quirks, availability)

    final override fun leftOut(body: AnthropicTurnBody): List<String> = unknowns.of(body)

    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        buildResponsesTurn(body, compact, sessionId, availability = null)

    /** Builds the base Responses turn, reusing a request-local [availability] snapshot when the caller already
     *  computed it for the same source tools and messages. */
    protected open fun buildResponsesTurn(
        body: AnthropicTurnBody,
        compact: Boolean,
        sessionId: String?,
        availability: ResponsesDynamicToolChanges.Availability?,
    ): BuiltTurn {
        val capped = body.withOutputCap(OutputCap(catalog).of(catalog.stripSuffixes(body.typed.model)))
        val built = parts.builder.build(
            capped.typed,
            capped.raw,
            parts.turnOptions.build(capped, compact, sessionId),
            availability,
        )
        return BuiltTurn(
            built.req,
            built.meta,
            perTurnHeaders(built.meta) + liteShape.header(built.meta.route.upstreamModel),
            toolSearch = built.toolSearch,
        )
    }

    final override fun streamTranslator(meta: TurnMeta, signals: TurnSignals): StreamTranslator =
        parts.turnSeams.streamTranslator(meta, signals)

    final override fun foldPolicy(meta: TurnMeta): FoldPolicy? =
        parts.turnSeams.foldPolicy(meta)

    /** Whether THIS provider's upstream actually speaks the Responses WebSocket. False by default:
     *  the quirk table is shared by every openai-responses provider (codex, grok, openai-platform),
     *  so an operator setting websocket = true under [providers.xai.quirks] would otherwise make
     *  grok open a WebSocket to api.x.ai and fail every round into SSE (review of #72). Only a
     *  provider that has PROVEN the protocol against its own upstream overrides this. */
    protected open val supportsWebSocket: Boolean = false

    /** Endpoint-owned handshake negotiation and prefix admission, never executor selection. */
    protected open val webSocketPolicy: ResponsesWebSocketPolicy = ResponsesWebSocketPolicy()

    /** ws-transport WS-3: non-null ONLY when the operator opted in AND this provider's upstream
     *  was actually probed. With the quirk off no WsUpstream is constructed and the request path is
     *  byte-identical to before the overlay landed — the property that makes it safe to ship.
     *
     *  LAZY, not an eager val: [supportsWebSocket] is overridden by subclasses, whose own
     *  properties are assigned AFTER this base constructor runs. Computing it eagerly read the
     *  override before it existed, so EVERY provider got null and the overlay could never arm —
     *  caught by WsQuirkWiringTest, and it would have silently disabled the feature in production. */
    final override val wsRunner: WsRoundRunner? by lazy {
        ResponsesWsSupport(log, extraHeaders = WsExtraHeaders { extraHeaders(it) }, policy = webSocketPolicy)
            .runner(
                quirks.backend.webSocket,
                supportsWebSocket,
                upstreamUrl,
                quirks.backend.webSocketPrefill,
                quirks.backend.webSocketIdleCloseMs to quirks.backend.webSocketMaxAgeMs,
            )
    }

    final override fun amendBodyOnFailure(status: Int, responseText: String, bodyJson: String): String? =
        parts.failureAmend.amendBodyOnFailure(status, responseText, bodyJson)

    // Every turn, compaction included (2026-09-02, see ResponsesTurnSeams.reanchorPolicy).
    final override fun reanchorPolicy(meta: TurnMeta): ReanchorPolicy? =
        parts.turnSeams.reanchorPolicy(meta)

    /** Final so no subclass can skip the second step (fix 3, 2026-10-26): its own per-turn resources go first,
     *  since a turn they end may still record reasoning, then the stop waits for the reasoning records still
     *  queued for the disk, which a restart restores. */
    final override fun onHeadStop() {
        cancelTurnResources()
        parts.onHeadStop()
    }

    /** #525: what a Responses turn keeps across turns is its conversation's reasoning, on disk, and the next daemon
     *  reads again a conversation this one wrote (ReasoningCache.adopt). So a head finishes the answers it is giving
     *  beside the next daemon. Codex's code mode keeps more, and hands it over in [onHeadRetire] (2026-11-12). */
    override val finishesTurnsWhenRetired: Boolean get() = true

    /** From here each reasoning record lands on disk before its turn goes on, since the next daemon reads the file
     *  when the conversation's next turn reaches it. A subclass that overrides this calls it first. */
    override fun onHeadRetire() {
        parts.onHeadRetire()
    }

    /** A subclass's per-turn resources to cancel when the head stops ([onHeadStop]); none by default. */
    protected open fun cancelTurnResources() {}
}
