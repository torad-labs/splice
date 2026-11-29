// Native OpenAI Chat for a legacy head or a direct provider. Both use the provider's own wire and the server's
// keyed turn admission. A legacy head still answers Anthropic-style requests and launches on its own route.
package splice.server

import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.util.LogSink
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import splice.server.client.ClientMinimum
import splice.server.client.OpenAiNotice
import splice.server.ledger.LedgerTurn
import splice.server.ledger.ROUTE_CHAT
import splice.server.path.RequestPaths
import splice.share.CappedBodies
import splice.share.HEAD_API_ROOT
import splice.share.OutwardAsk
import splice.share.OutwardHeaders
import splice.share.RefusalShape
import splice.share.RefusalVoice
import splice.share.ShareCatalog
import kotlin.time.Duration

internal class OpenAiRoute(
    private val parts: ServerParts,
    private val io: CoroutineDispatcher,
    log: LogSink,
    private val keepalive: Duration?,
    private val minimum: ClientMinimum,
    private val streamIdleMs: Long,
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
    internal data class Asked(val key: ServerKey, val command: ServedCommand, val endpoint: ChatEndpoint)

    suspend fun answer(call: ApplicationCall, asked: Asked, api: Api) {
        if (api.completion) {
            val told = minimum.told(call, asked.key.person)
            if (told != null) return outdated(call, asked, told)
            admission.served(call, asked.key, asked.command, ROUTE_CHAT) { turn ->
                relayed(call, asked, api, turn)
            }
        } else {
            if (admission.refusesAccess(call, asked.key, asked.command)) return
            if (!asked.command.running()) return catalog.notRunning(call, asked.command.name)
            watched.turn(call, slot = null) { relayed(call, asked, api) }
        }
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

    /** The shared native dispatch seam. Parse/meter once, then pass the admitted turn's ID to its live pool. */
    private suspend fun relayed(call: ApplicationCall, asked: Asked, api: Api, turn: LedgerTurn? = null) {
        val sent = sent(call, asked.endpoint) ?: return
        val chat = if (api.completion) asked.endpoint.server.chat(sent) else ChatAsk(sent, stream = null)
        val whole = api.model?.let { ModelLookup(it, asked.command.name) } ?: chat.whole
        val every = keepalive?.takeIf { chat.stream != null }
        val ask = OutwardAsk(chat.body, headers(call, asked), chat.stream, whole, every, streamIdleMs)
        val path = api.path + bound.query(paths.query(call))
        val preferred = parts.people.of(asked.key.person).preferred
        val way = ProviderWay(asked.command, path, asked.endpoint.server.base, parts.upstreams, preferred, turn?.id)
        turn?.chat = chat
        turn?.way = way
        try {
            relay.outward(call, ask, way)
        } finally {
            way.end()
        }
    }

    private suspend fun headers(call: ApplicationCall, asked: Asked): OutwardHeaders {
        val own = withContext(io) { asked.endpoint.server.headers() }
        // The native provider relay authenticates only the key holder; neither side supplies a delegated actor.
        val forwarded = asked.endpoint.forwarded.filterNot(::reservedActor)
        return bound.headers(call, forwarded, own.filterKeys { !reservedActor(it) })
    }

    private fun reservedActor(name: String): Boolean = name.equals(ON_BEHALF_OF, ignoreCase = true)
}

private const val CHAT_API = "/chat/completions"
private const val MODELS_API = "/models"
private const val ON_BEHALF_OF = "X-Splice-On-Behalf-Of"
