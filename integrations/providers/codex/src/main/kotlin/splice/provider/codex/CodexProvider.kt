// NEW: the codex Provider — the shared openai-responses base (ResponsesProvider) with codex quirks
// (chatgpt-oauth, account_id header, first-message-hash cache key, max effort ceiling, summary
// supported, spark drops summary). The reasoning-policy wiring lives in the base; this class adds
// ONLY the ChatGPT-Account-ID header, codex-rs's per-turn routing/session headers
// (CodexRoutingHeaders) and the codex quirk profile.
package splice.provider.codex

import splice.codemode.bridge.CODE_MODE_TOOL_NAME
import splice.codemode.bridge.CODE_MODE_WAIT_TOOL_NAME
import splice.codemode.bridge.CodexCodeModeWiring
import splice.core.auth.Credentials
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.TurnMeta
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesProvider
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesReplies
import splice.dialect.responses.request.ResponsesDynamicToolChanges
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.dialect.responses.stream.FoldConfig
import splice.dialect.responses.websocket.CODEX_TURN_STATE_HEADER
import splice.dialect.responses.websocket.ResponsesWebSocketPolicy
import splice.provider.codex.failure.CodexReplies
import splice.provider.codex.request.CodexRequestConstraints
import splice.provider.codex.speed.CodexSpeed
import splice.upstream.BuiltTurn
import splice.upstream.ProviderTuning
import splice.upstream.RequestRefusal
import splice.upstream.ResponsesRelay
import splice.upstream.failure.Replies
import splice.upstream.transport.UpstreamResponse

public class CodexProvider(
    tuning: ProviderTuning,
    reasoning: ReasoningSettings,
    quirks: ResponsesQuirks = CodexQuirks().defaultQuirks(),
    private val accountIdHeader: Boolean = true,
    /** Daemon log sink — forwarded to ResponsesProvider so its diagnostics reach
     *  /mgmt/logs and not stderr alone (wall kt-no-println, 2026-07-27). */
    log: LogSink = LogSink(DaemonLog::write),
    private val codeMode: CodexCodeModeWiring = CodexCodeModeWiring(),
    /** gpt-speed: each session's speed tier on its requests (CodexSpeed). The default asks for none. */
    private val speed: CodexSpeed = CodexSpeed(),
) : ResponsesProvider(
    tuning,
    reasoning,
    quirks,
    // The backend cuts these models' reasoning at 518n-2 tokens: their turns run round by round, so a round CodexReplies
    // reads as cut is continued with this marker (failure-handling slice 4; changing either takes a build).
    FoldConfig(CodexReplies.cutModels, CodexReplies.CONTINUE_THINKING),
    log,
    // Install this head's reading before the base initializes its Responses terminal handling.
    replies = Replies(ResponsesReplies, CodexReplies),
) {

    private val media = ResponsesToolResultMedia(quirks)

    /** Proven against the live ChatGPT backend by the WS-0 spike
     *  (.dev/research/spikes/responses-websocket.md): handshake, event vocabulary and
     *  previous_response_id chaining all confirmed. No other Responses upstream has been probed. */
    override val supportsWebSocket: Boolean = true

    private val routing = CodexRoutingHeaders()

    /** codex-rs's per-turn routing/session headers — the measurement is in CodexRoutingHeaders. */
    override fun perTurnHeaders(meta: TurnMeta): Map<String, String> = routing.forTurn(meta)

    protected override fun requestRefusal(
        body: AnthropicTurnBody,
        availability: ResponsesDynamicToolChanges.Availability,
    ): RequestRefusal? = super.requestRefusal(body, availability) ?: CodexRequestConstraints.refusal(body.typed)

    /** This path sees numeric max_tokens, not whether the caller chose it or Claude CLI supplied its default.
     *  It does not enforce a generation ceiling. Reported usage and deadlines are not token-cap enforcement. */
    protected override fun buildResponsesTurn(
        body: AnthropicTurnBody,
        compact: Boolean,
        sessionId: String?,
        availability: ResponsesDynamicToolChanges.Availability?,
    ): BuiltTurn {
        val tools = availability ?: ResponsesDynamicToolChanges.availability(body.typed)
        val base = super.buildResponsesTurn(body, compact, sessionId, tools)
        val built = routing.oneThread(codeMode.prepareTurn(media, body, sessionId, base, tools))
        return speed.applied(built, sessionId, body.agentId)
    }

    override fun onRouteStart() {
        codeMode.onStart()
    }

    override fun cancelTurnResources() {
        codeMode.onHeadStop()
    }

    /** #525 (2026-11-12): a head that runs code mode finishes its answers at a restart too. Each conversation it is
     *  answering stays this daemon's until its last turn here ends, and the next daemon reads it from the disk at its
     *  next turn; every other conversation is stopped now and is the next daemon's (CodeModeHandover). */
    override fun onHeadRetire() {
        super.onHeadRetire()
        codeMode.onHeadRetire()
    }

    /** codex-rs 14a477ea8 codex-api/src/sse/responses.rs:65-71 captures the first HTTP token. */
    override fun observeResponseHeaders(meta: TurnMeta, response: UpstreamResponse) {
        meta.upstreamHeaders.capture(CODEX_TURN_STATE_HEADER, response.header(CODEX_TURN_STATE_HEADER))
    }

    /** A request Codex or the ChatGPT app sent the gateway goes on with the headers they wrote for this backend. */
    override val responsesRelay: ResponsesRelay by lazy { CodexResponsesRelay(catalog) }

    /** Keep this route's measured negotiation and warmup surface out of ordinary Responses heads. */
    protected override val webSocketPolicy: ResponsesWebSocketPolicy = ResponsesWebSocketPolicy(
        negotiationHeaders = mapOf("OpenAI-Beta" to "responses_websockets=2026-02-06"),
        additionalToolsPrefillOnly = true,
        runtimeCalls = setOf(CODE_MODE_TOOL_NAME, CODE_MODE_WAIT_TOOL_NAME),
    )

    /** The extra headers the head's config names are laid over these by the base (ResponsesProvider.extraHeaders). */
    override fun providerHeaders(creds: Credentials): Map<String, String> = buildMap {
        put("Accept", "text/event-stream")
        val accountId = (creds as? Credentials.Bearer)?.accountId
        if (accountIdHeader && accountId != null) {
            put("ChatGPT-Account-ID", accountId)
        }
    }
}
