// NEW: the openai-chat provider — the "any OpenAI-compatible vendor, zero Kotlin" payoff.
// Ollama / OpenRouter / LM Studio / DeepSeek all speak Chat Completions; a new vendor is a TOML
// table (base_url + api-key + models) instantiating THIS provider with the chat dialect. api-key
// auth (env or file). The stream machine is the chat translator (different SSE shape from
// Responses). This proves the dialect axis: one new dialect unlocks a whole family of backends.
package splice.provider.openai
import splice.core.model.OutputCap
import splice.core.parse.AnthropicTurnBody
import splice.core.pool.UpstreamPool
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayNow
import splice.core.turn.TurnMeta
import splice.dialect.chat.ChatQuirks
import splice.dialect.chat.ChatRequestBuilder
import splice.dialect.chat.ChatResendOnce
import splice.dialect.chat.ChatStreamTranslator
import splice.dialect.chat.ChatTurnContext
import splice.dialect.chat.ID_SLOT_FIELD
import splice.dialect.chat.SlotAffinity
import splice.dialect.chat.failure.ChatReplies
import splice.dialect.chat.usertext.ChatPlacements
import splice.upstream.BuiltTurn
import splice.upstream.ChatPoolModels
import splice.upstream.PoolRoute
import splice.upstream.PoolTurnModel
import splice.upstream.Provider
import splice.upstream.ProviderIdentity
import splice.upstream.ProviderTuning
import splice.upstream.ReanchorPolicy
import splice.upstream.RequestPlacements
import splice.upstream.StreamTranslator
import splice.upstream.TurnEnd
import splice.upstream.TurnSignals
import splice.upstream.VendorRoute
import splice.upstream.failure.Replies

public class OpenAiChatProvider(
    private val tuning: ProviderTuning,
    private val quirks: ChatQuirks,
    /** Asked at each turn's build, so a PATCH of showReasoning reaches the next turn. */
    private val display: ReasoningDisplayNow = ReasoningDisplayNow { ReasoningDisplay.TEXT },
    /** V4-165: set only for a provider with slot_affinity (a llama-server runtime). */
    affinity: SlotAffinity? = null,
    /** This head's reading of its own failures: the Chat standard, and the deviation its arm declared (a local
     *  runtime's own shapes, xAI's expired token). */
    override val replies: Replies = Replies(ChatReplies),
    /** Server mode (F4): set for a provider that lists upstreams, whose turns each go to one of [pool]'s servers. */
    private val pool: UpstreamPool? = null,
    /** Set only when this provider's catalog is authoritative from live pool members. */
    private val poolModels: ChatPoolModels? = null,
) : Provider, ProviderIdentity by tuning, RequestPlacements by ChatPlacements() {

    /** A provider that is several servers names its first here, for what asks the provider where it is; each turn
     *  is sent where its [route] says. */
    override val upstreamUrl: String
        get() = "${pool?.upstreams?.firstOrNull()?.base ?: tuning.locations.baseUrl}$CHAT_PATH"
    override val replayReasoning: Boolean = false // chat dialect has no encrypted-reasoning replay
    override val showReasoning: ReasoningDisplay get() = display()

    private val builder = ChatRequestBuilder(quirks, display, affinity)

    /** #525: a chat turn keeps nothing on disk, so a head finishes the answers it is giving beside the next daemon.
     *  Not where it pins conversations to a local runtime's slots ([SlotAffinity]): the next daemon starts with every
     *  slot free, and would give this turn's slot to another conversation while the turn still streams from it. */
    override val finishesTurnsWhenRetired: Boolean = affinity == null

    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn {
        val upstreamModel = catalog.stripSuffixes(body.typed.model)
        val capped = body.withOutputCap(OutputCap(catalog).of(upstreamModel))
        val built = builder.build(capped.typed, upstreamModel, compact, sessionId, capped.raw)
        // The slot is held until the gateway says the turn is over (BuiltTurn.onEnd); the slot id
        // routes the turn and is no part of what it asks (BuiltTurn.routingFields).
        return BuiltTurn(
            built.req,
            built.meta,
            onEnd = built.lease?.let { lease -> TurnEnd(lease::end) },
            routingFields = setOf(ID_SLOT_FIELD),
        )
    }

    /** The turn's place among this provider's servers: the one that served its session's last turn while
     *  that is healthy (F11), else its person's preferred one while that is healthy, else the healthy one with the least
     *  in flight (server mode, F4). Null for a provider that is one server. */
    override fun route(meta: TurnMeta): VendorRoute? =
        pool?.let {
            val relay = meta.route.relay
            val model = poolModels?.let { observation -> PoolTurnModel(meta.route.upstreamModel, observation) }
            PoolRoute(it, relay.preferredUpstream, meta.scope.sessionId, CHAT_PATH, relay.servedTurn, model)
        }

    /** An unknown vendor error code before any content is sent once more (retry totality); nothing else re-anchors. */
    override fun reanchorPolicy(meta: TurnMeta): ReanchorPolicy = ChatResendOnce

    override fun streamTranslator(meta: TurnMeta, signals: TurnSignals): StreamTranslator =
        ChatStreamTranslator(
            ChatTurnContext(
                clientGone = signals.clientGone,
                watchdogFired = signals.watchdogFired,
                idleCapMs = watchdog.streamIdle.inWholeMilliseconds,
                totalCapMs = watchdog.totalCap.inWholeMilliseconds,
                replies = replies,
                owner = auth.owner,
                stopSequences = meta.route.stopSequences,
            ),
        )
}

// The route a Chat Completions turn is posted to, under the server's API root.
private const val CHAT_PATH = "/chat/completions"
