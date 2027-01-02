// Native OpenAI Chat for a legacy head or a direct provider. Both use the provider's own wire and the server's
// keyed turn admission. A legacy head still answers Anthropic-style requests and launches on its own route.
package splice.server.routes

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.pool.UpstreamPool
import splice.core.server.HEAD_API_ROOT
import splice.core.server.OutwardAsk
import splice.core.server.OutwardHeaders
import splice.core.turn.TurnLifecycleDecision
import splice.core.util.LogSink
import splice.core.weights.ModelPin
import splice.core.weights.ModelStamps
import splice.core.weights.REQUESTED_MODEL_HEADER
import splice.core.weights.StampRule
import splice.core.weights.Unproven
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import splice.core.wire.HttpStatus
import splice.core.wire.SHOULD_RETRY_HEADER
import splice.http.CappedBodies
import splice.http.RefusalShape
import splice.http.RefusalVoice
import splice.server.caller.NativeChatAccess
import splice.server.caller.NativeKeys
import splice.server.caller.TurnIdentity
import splice.server.client.OpenAiNotice
import splice.server.ledger.LedgerTurn
import splice.server.ledger.ROUTE_CHAT
import splice.server.path.RequestPaths
import splice.server.pool.PoolModelListing
import splice.server.pool.PoolModelTurn
import splice.server.profile.ServerKey
import splice.server.profile.ServerParts
import splice.server.relay.AdmittedRelay
import splice.server.relay.ChatAsk
import splice.server.relay.ChatEndpoint
import splice.server.relay.ProviderBound
import splice.server.relay.ProviderWay
import splice.server.relay.SERVER_ERROR_PREFIX
import splice.server.relay.ServedCommand
import splice.server.relay.TurnAdmission
import splice.server.relay.TurnPreparation
import splice.server.relay.WatchedRelay
import splice.server.relay.ordinaryPreparation
internal class OpenAiRoute(
    private val parts: ServerParts,
    private val io: CoroutineDispatcher,
    log: LogSink,
    private val routing: HeadRouting,
    private val nativeKeys: NativeKeys? = null,
    private val access: NativeChatAccess = NativeChatAccess(),
) {
    val voice = RefusalVoice(SERVER_ERROR_PREFIX, RefusalShape.OPENAI)
    private val catalog = ShareCatalog(parts.heads, io, voice)
    private val relay = parts.carriers.relay.speaking(voice)
    private val bodies = CappedBodies(voice)
    private val bound = ProviderBound(parts.keys, log)
    private val watched = WatchedRelay(parts.limits.load.answers)
    private val admission = TurnAdmission(parts, voice, catalog, watched)
    private val paths = RequestPaths()
    private val chatPath = listOf(HEAD_API_ROOT, "chat", "completions")
    private val modelsPath = listOf(HEAD_API_ROOT, "models")
    private val notice = OpenAiNotice()
    private val stamps = ModelStamps()
    private val poolModels = PoolModelListing(voice)
    private val listing = ProviderModelListing(parts, voice)

    internal data class Api(val path: String, val model: String? = null) {
        val completion: Boolean get() = path == CHAT_API
    }

    /** Identifies the wire shape even before the key is admitted and the target is resolved. */
    fun api(call: ApplicationCall, path: List<String>): Api? {
        val method = call.request.httpMethod
        val rest = path.drop(1)
        // Claude Code and the Anthropic SDKs ask for the legacy head's models using this header.
        val models = method == HttpMethod.Get && ANTHROPIC_VERSION_HEADER !in call.request.headers
        return when {
            method == HttpMethod.Post && rest == chatPath -> Api(CHAT_API)
            models && rest == modelsPath -> Api(MODELS_API)
            models && rest.take(modelsPath.size) == modelsPath ->
                Api(MODELS_API, model = rest.drop(modelsPath.size).joinToString("/"))
            else -> null
        }
    }

    /** An authenticated route target. The same command governs grants, caps, the live pool and the ledger. */
    internal data class Asked(
        val key: ServerKey,
        val command: ServedCommand,
        val endpoint: ChatEndpoint,
        val delegated: Boolean = false,
    )

    suspend fun answer(call: ApplicationCall, asked: Asked, api: Api) {
        if (api.completion) {
            val told = routing.minimum.told(call, TurnIdentity.of(call, asked.key).person)
            if (told != null) return outdated(call, asked, told)
            admission.served(call, asked.key, asked.command, ROUTE_CHAT, ChatRelay(call, asked, api))
        } else {
            models(call, asked, api)
        }
    }

    /** The command's models, from the catalog the door serves (ProviderModelListing), never from its provider's own
     *  list: a model listed here is one a completion on this route runs. */
    private suspend fun models(call: ApplicationCall, asked: Asked, api: Api) {
        if (admission.refusesAccess(call, asked.key, asked.command)) return
        if (!asked.command.running()) return catalog.notRunning(call, asked.command.name)
        listing.answer(call, asked.command, api.model)
    }

    private suspend fun outdated(call: ApplicationCall, asked: Asked, told: String) {
        if (admission.refusesAccess(call, asked.key, asked.command)) return
        val denied = admission.refusesNotice(call, asked.key, asked.command)
        if (denied || routing.minimum.refused(call, voice, told)) return
        // The notice is splice's own text in a completion's place, which no weights gave.
        if (REQUESTED_MODEL_HEADER in call.request.headers) {
            return voice.refuse(call, HttpStatus.BAD_GATEWAY, told, Unproven.UNKNOWN.code)
        }
        val sent = sent(call, asked.endpoint) ?: return
        notice.answer(call, sent, told)
    }

    private suspend fun sent(call: ApplicationCall, endpoint: ChatEndpoint): ByteArray? {
        val limits = endpoint.limits()
        return bodies.read(call, limits.maxBytes, limits.readTimeoutMs)
    }

    private inner class ChatRelay(
        private val call: ApplicationCall,
        private val asked: Asked,
        private val api: Api,
    ) : AdmittedRelay {
        private var parsed: ChatAsk? = null
        private var placement: PoolModelTurn? = null

        /** The weights the client named, or null when it named none. */
        private var pin: String? = null

        override suspend fun prepare(): TurnPreparation? = if (refusesPin()) null else placed()

        /** Reads the weights [call] names; true once it is refused, for a name that is no digest or a provider whose
         *  answers could not prove it. */
        private suspend fun refusesPin(): Boolean {
            val named = stamps.pin(call.request.headers.getAll(REQUESTED_MODEL_HEADER))
            pin = (named as? ModelPin.Pinned)?.digest
            val why = when {
                named == ModelPin.Malformed -> PIN_MALFORMED
                pin != null && !asked.endpoint.server.stampsModel -> PIN_UNPROVABLE
                else -> return false
            }
            voice.refuse(call, HttpStatus.BAD_REQUEST, why)
            return true
        }

        private suspend fun placed(): TurnPreparation? {
            val pool = parts.upstreams.pool(asked.command)?.takeIf { parts.upstreams.observation(it) != null }
                ?: return ordinaryPreparation
            val chat = readChat() ?: return null
            parsed = chat
            return onPool(pool, chat)
        }

        private suspend fun readChat(): ChatAsk? = sent(call, asked.endpoint)?.let(asked.endpoint.server::chat)

        private suspend fun onPool(pool: UpstreamPool, chat: ChatAsk): TurnPreparation? {
            val id = chat.model?.takeIf(String::isNotBlank)
            if (id == null) {
                voice.refuse(call, HttpStatus.BAD_REQUEST, "a model ID is required for this pool")
                return null
            }
            val observed = parts.upstreams.observation(pool)
            if (observed?.rows?.any { it.id == id } != true) {
                val down = parts.upstreams.noneUp(pool)
                if (down == null) {
                    poolModels.missing(call, observed, pool.recheckSeconds)
                } else {
                    poolModels.unavailable(call, down.message, down.retryAfterSeconds)
                }
                return null
            }
            val preferred = parts.people.of(TurnIdentity.of(call, asked.key).person).preferred
            placement = PoolModelTurn(pool, id, preferred) { parts.upstreams.observation(pool) }
            return TurnPreparation(placement)
        }

        override suspend fun relay(turn: LedgerTurn) {
            val policy = access.resolve(call, asked)
            val chat = parsed ?: readChat() ?: return
            val observed = admitLifecycle(chat) ?: return
            if (observed.lifecycle != null) turn.chat = observed
            val outgoing = if (policy == null) observed else policy.apply(call, voice, observed) ?: return
            // The ledger still reads the provider's meter and the client's original streaming preference.
            turn.chat = observed
            val every = routing.keepalive?.takeIf { observed.stream != null }
            val ask = OutwardAsk(
                outgoing.body,
                headers(call, asked, pin),
                outgoing.stream,
                outgoing.whole,
                every,
                routing.streamIdleMs,
                outgoing.lifecycle,
                StampRule(pin).takeIf { asked.endpoint.server.stampsModel },
            )
            forward(turn, ask)
        }

        private suspend fun admitLifecycle(chat: ChatAsk): ChatAsk? {
            val principal = nativeKeys?.begin(call, asked) ?: return chat
            return when (val decision = access.admit(call, asked, chat.model, principal)) {
                is TurnLifecycleDecision.Denied -> {
                    call.response.header(SHOULD_RETRY_HEADER, "false")
                    voice.refuse(call, decision.status, decision.reason)
                    null
                }
                is TurnLifecycleDecision.Admitted -> chat.copy(lifecycle = decision.observer)
                TurnLifecycleDecision.NotApplicable -> chat
            }
        }

        private suspend fun forward(turn: LedgerTurn, ask: OutwardAsk) {
            val path = api.path + bound.query(paths.query(call))
            val preferred = parts.people.of(TurnIdentity.of(call, asked.key).person).preferred
            val way = ProviderWay(
                asked.command,
                path,
                asked.endpoint.server.base,
                parts.upstreams,
                preferred,
                turn.id,
                placement,
            )
            turn.way = way
            try {
                relay.outward(call, ask, way)
            } finally {
                way.end()
            }
        }
    }

    private suspend fun headers(call: ApplicationCall, asked: Asked, pin: String?): OutwardHeaders {
        val own = withContext(io) { asked.endpoint.server.headers() }
        val named = pin?.let { mapOf(REQUESTED_MODEL_HEADER to it) }.orEmpty()
        return bound.headers(call, asked.endpoint.forwarded, own + named)
    }
}

private const val CHAT_API = "/chat/completions"
private const val MODELS_API = "/models"

private const val PIN_MALFORMED =
    "$REQUESTED_MODEL_HEADER must be sent once, as the 64 lowercase hex digits of one SHA-256"
private const val PIN_UNPROVABLE = "this provider's answers do not say which weights gave them, so it cannot serve a " +
    "call that names its weights; a provider whose servers stamp their answers sets model_stamp = true"
