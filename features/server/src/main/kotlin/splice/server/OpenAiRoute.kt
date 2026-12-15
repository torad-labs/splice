// Native OpenAI Chat for a legacy head or a direct provider. Both use the provider's own wire and the server's
// keyed turn admission. A legacy head still answers Anthropic-style requests and launches on its own route.
package splice.server

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.pool.UpstreamPool
import splice.core.turn.ActiveToolSurface
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.util.LogSink
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import splice.core.wire.HttpStatus
import splice.server.caller.NativeGym
import splice.server.caller.TurnIdentity
import splice.server.client.OpenAiNotice
import splice.server.ledger.LedgerTurn
import splice.server.ledger.ROUTE_CHAT
import splice.server.path.RequestPaths
import splice.server.pool.PoolModelListing
import splice.server.pool.PoolModelTurn
import splice.share.CappedBodies
import splice.share.HEAD_API_ROOT
import splice.share.OutwardAsk
import splice.share.OutwardHeaders
import splice.share.RefusalShape
import splice.share.RefusalVoice
import splice.share.ShareCatalog

internal class OpenAiRoute(
    private val parts: ServerParts,
    private val io: CoroutineDispatcher,
    log: LogSink,
    routing: HeadRouting,
    private val gym: NativeGym? = null,
    private val access: NativeChatAccess = NativeChatAccess(),
) {
    private val minimum = routing.minimum
    private val keepalive = routing.keepalive
    private val streamIdleMs = routing.streamIdleMs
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
            val told = minimum.told(call, TurnIdentity.of(call, asked.key).person)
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
        if (admission.refusesNotice(call, asked.key, asked.command) || minimum.refused(call, voice, told)) return
        val sent = sent(call, asked.endpoint) ?: return
        notice.answer(call, sent, told)
    }

    private suspend fun sent(call: ApplicationCall, endpoint: ChatEndpoint): ByteArray? {
        val limits = endpoint.limits()
        return bodies.read(call, limits.maxBytes, limits.readTimeoutMs)
    }

    /** Only bound sessions have a second edit, after the provider has attached its usage readers. */
    private suspend fun relayed(call: ApplicationCall, asked: Asked, api: Api, native: NativeRelay) {
        val original = native.chat
        val every = keepalive?.takeIf { original.stream != null }
        val surface = native.surface
        val chat = if (surface == null) {
            original
        } else {
            OpenAiToolSurfaceEdits(surface).apply(call, voice, original) ?: return
        }
        val ask = OutwardAsk(chat.body, headers(call, asked), chat.stream, chat.whole, every, streamIdleMs, chat.gym)
        val path = api.path + bound.query(paths.query(call))
        val preferred = parts.people.of(TurnIdentity.of(call, asked.key).person).preferred
        val way = ProviderWay(
            asked.command,
            path,
            asked.endpoint.server.base,
            parts.upstreams,
            preferred,
            native.turn?.id,
            native.placement,
        )
        // The ledger still reads the provider's meter and the client's original streaming preference.
        native.turn?.chat = original
        native.turn?.way = way
        try {
            relay.outward(call, ask, way)
        } finally {
            way.end()
        }
    }

    private data class NativeRelay(
        val chat: ChatAsk,
        val turn: LedgerTurn? = null,
        val placement: PoolModelTurn? = null,
        val surface: ActiveToolSurface? = null,
    )

    private inner class ChatRelay(
        private val call: ApplicationCall,
        private val asked: Asked,
        private val api: Api,
    ) : AdmittedRelay {
        private var parsed: ChatAsk? = null
        private var placement: PoolModelTurn? = null
        private var surface: ActiveToolSurface? = null

        // Admission has verified this key and command. Gym correlation is optional and cannot grant or lift policy.
        private fun resolve(resolver: ToolSurfacePolicyResolver): ActiveToolSurface? {
            val headers = call.request.headers
            val session = headers.getAll(LocalLaunchHeaders.GYM_SESSION)?.singleOrNull() ?: return null
            val owner = headers.getAll(LAUNCH_OWNER_HEADER)?.singleOrNull() ?: return null
            val principal = TurnIdentity.of(call, asked.key)
            return resolver.resolveNative(session, owner, principal.actor.prefix, principal.person, asked.command.name)
        }

        override suspend fun prepare(): TurnPreparation? {
            surface = access.policyResolver?.let(::resolve)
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
            val chat = parsed ?: readChat() ?: return
            val observed = gym?.begin(call, asked)?.let { chat.copy(gym = it) } ?: chat
            if (observed.gym != null) turn.chat = observed
            relayed(call, asked, api, NativeRelay(observed, turn, placement, surface))
        }
    }

    private suspend fun headers(call: ApplicationCall, asked: Asked): OutwardHeaders {
        val own = withContext(io) { asked.endpoint.server.headers() }
        return bound.headers(call, asked.endpoint.forwarded, own)
    }
}

private const val CHAT_API = "/chat/completions"
private const val MODELS_API = "/models"
