// NEW: server mode (docs/specs/server-mode.md, F4). The servers behind this machine's providers, as server mode asks
// about them: operator status, admission and native Chat relays. The daemon owns one live pool per provider,
// shared by all routes that serve it.
package splice.server.relay

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.pool.UpstreamPool
import splice.core.server.AnswerReading
import splice.core.server.ServedTokens
import splice.core.server.SharedHead
import splice.core.server.StreamEdit
import splice.core.server.UpstreamRefusal
import splice.core.server.UpstreamState
import splice.core.server.UpstreamStatePolicy
import splice.core.server.UpstreamStateReading
import splice.core.server.WholeEdit
import splice.core.topology.ServerState
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolObservation
import splice.server.pool.PoolReadinessEvidence
import splice.server.routes.ServerAnswer
import java.time.Clock

/** The daemon's pools: one for each provider that lists `[[providers.<p>.upstreams]]` and has a head. A daemon whose
 *  providers are each one server has none, which is what the defaults answer. */
public interface HeadUpstreams {
    /** Every pool, in the order their providers' heads were built. */
    public fun all(): List<UpstreamPool> = emptyList()

    /** The pool the head [head] sends its turns to, by its key in splice.toml; null when its provider is one server. */
    public fun of(head: String): UpstreamPool? = null

    /** The pool of a provider named directly, independent of any head key. */
    public fun ofProvider(provider: String): UpstreamPool? = null

    /** Current checked model evidence, or null when there is no roster observer for this provider. */
    public fun modelSnapshot(provider: String): PoolObservation? = null

    /** A native Chat provider and the names its grants may use, independent of any head. */
    public fun providerChat(provider: String): ProviderChat? = null

    /** The server-wide external signal, if configured, including for providers with no pool. */
    public fun availability(): UpstreamStateReading? = null

    /** The provider of the head [head] as an OpenAI-style client's requests reach it; null when that provider does
     *  not speak openai-chat, which is what the default answers. */
    public fun chat(head: String): ChatServer? = null

    /** The caller's headers that ride on to the provider of the head [head], by lowercase name: the ones that
     *  provider's `forward_headers` names, whatever dialect it speaks and whichever route the request came on. Every
     *  other header a caller sends stays on this machine. None by default. */
    public fun forwarded(head: String): List<String> = emptyList()

    /** What [tokens] on [model] cost at the rate card of the head [head]'s provider, in USD; null when the model has no
     *  card there, which is what the default answers. */
    public fun price(head: String, model: String, tokens: ServedTokens): Double? = null

    /** What [tokens] on [model] cost at the directly served provider's rate card. */
    public fun providerPrice(provider: String, model: String, tokens: ServedTokens): Double? = null

    /** Each provider paid for by the hour (F10, `hourly_usd`), by its key in splice.toml, with what it costs an hour in
     *  USD. None by default. */
    public fun hourly(): Map<String, Double> = emptyMap()
}

/** A provider that speaks openai-chat, as the listener relays an OpenAI-style client's requests to it. */
public interface ChatServer {
    /** Its API root without a trailing slash, used only when it has no pool. */
    public val base: String

    /** Whether its answers say which weights gave them (`model_stamp`). Only then can a call name its weights. */
    public val stampsModel: Boolean get() = false

    /** What a request to it carries in place of the caller's key: the provider's configured headers and its own key
     *  as it stands now. Blocking: the key may be read from its file. */
    public suspend fun headers(): Map<String, String>

    /** The chat request a client [sent], as the provider's server gets it. */
    public fun chat(sent: ByteArray): ChatAsk
}

/** Body limits from the live configuration governing the endpoint, not from the caller. */
public data class ChatBodyLimits(val maxBytes: Int, val readTimeoutMs: Long)

public fun interface ChatLimits {
    public operator fun invoke(): ChatBodyLimits
}

/** Everything the native Chat relay needs from either a legacy head or a direct provider. */
public data class ChatEndpoint(
    val server: ChatServer,
    val forwarded: List<String>,
    val limits: ChatLimits,
)

/** A direct provider's native endpoint and the names grants can call it by. */
public data class ProviderChat(val endpoint: ChatEndpoint, val callableAs: Set<String>)

/** One chat request on its way to a provider's server: its [body], what reads the events of its answer when that is a
 *  stream ([stream]; null for a request that asks for none), what reads it when it is not ([whole]), what both read of
 *  it for the ledger ([reading]), and the [model] the client asked for. */
public data class ChatAsk(
    val body: ByteArray,
    val stream: StreamEdit?,
    val whole: WholeEdit? = null,
    val reading: AnswerReading? = null,
    val model: String? = null,
    val lifecycle: splice.core.turn.TurnLifecycleObserver? = null,
)

public class UpstreamApi(
    private val upstreams: HeadUpstreams,
    state: ServerState? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val policy = state?.let(::UpstreamStatePolicy)

    internal fun observation(pool: UpstreamPool): PoolObservation? = upstreams.modelSnapshot(pool.provider)

    internal val observations: List<PoolReadinessEvidence>
        get() = upstreams.all().map { pool ->
            val observed = observation(pool)
            val snapshot = observed ?: PoolObservation(
                pool.provider,
                pool.probeStates.map { PoolMemberObservation(it, models = null) },
            )
            PoolReadinessEvidence(snapshot, modelAware = observed != null)
        }

    /** Every upstream as it reads now: `{"upstreams": [{"provider", "name", "url", "healthy", "inflight"}]}`. */
    public fun list(): ServerAnswer {
        val rows = upstreams.all().flatMap { it.readings() }
        val body = buildJsonObject {
            put(
                "upstreams",
                buildJsonArray {
                    rows.forEach { row ->
                        add(
                            buildJsonObject {
                                put("provider", row.provider)
                                put("name", row.name)
                                put("url", row.url)
                                put("healthy", row.healthy)
                                put("inflight", row.inflight)
                            },
                        )
                    }
                },
            )
            upstreams.availability()?.let { put("state", stateRow(it)) }
        }
        return ServerAnswer.Done(HttpStatusCode.OK, body)
    }

    internal fun externalRefusal(): UpstreamRefusal? =
        upstreams.availability()?.let { policy?.refusal(it.signal, clock.instant()) }

    private fun stateRow(reading: UpstreamStateReading): JsonObject = buildJsonObject {
        val signal = reading.signal
        put(
            "state",
            when (signal.state) {
                UpstreamState.Up -> "up"
                UpstreamState.Starting -> "starting"
                is UpstreamState.Off -> "off"
            },
        )
        put("until", (signal.state as? UpstreamState.Off)?.until?.toString())
        put("message", policy?.refusal(signal, clock.instant())?.message ?: signal.message)
        put("last_error", reading.lastError)
        put("last_checked", reading.lastChecked?.toString())
    }

    /** The names a person can be set to prefer: every upstream of every pool, once each. */
    internal fun names(): List<String> = upstreams.all().flatMap { pool -> pool.upstreams.map { it.name } }.distinct()

    /** The live pool used by [command], if one is configured. */
    internal fun pool(command: ServedCommand): UpstreamPool? = when (command) {
        is HeadCommand -> upstreams.of(command.key)
        is ProviderCommand -> upstreams.ofProvider(command.key)
        UnroutedDoor -> null
    }

    internal fun providerChat(provider: String): ProviderChat? = upstreams.providerChat(provider)

    /** A legacy head supplies bounds and forwarded headers without being the relay's upstream. */
    internal fun legacyChat(head: SharedHead): ChatEndpoint? = upstreams.chat(head.key)?.let { server ->
        ChatEndpoint(server, forwarded(head.key)) {
            ChatBodyLimits(head.maxRequestBytes(), head.requestReadTimeoutMs())
        }
    }

    /** The caller's headers the provider of the head [head] has named to ride on to it, by lowercase name. */
    internal fun forwarded(head: String): List<String> = upstreams.forwarded(head)

    /** What [tokens] on [model] cost, from [command]'s rate card rather than a coincidentally named head. */
    internal fun price(command: ServedCommand, model: String, tokens: ServedTokens): Double? = when (command) {
        is HeadCommand -> upstreams.price(command.key, model, tokens)
        is ProviderCommand -> upstreams.providerPrice(command.key, model, tokens)
        UnroutedDoor -> null
    }

    /** Each provider paid for by the hour, with what it costs an hour in USD. */
    internal fun hourly(): Map<String, Double> = upstreams.hourly()

    /** The all-down diagnostic and the pool's recheck interval, from one health read. */
    internal fun noneUp(command: ServedCommand): UpstreamRefusal? = pool(command)?.let(::noneUp)

    internal fun noneUp(pool: UpstreamPool): UpstreamRefusal? {
        val members = synchronized(pool) { if (pool.up) null else pool.upstreams } ?: return null
        val why = if (members.isEmpty()) {
            "no upstream of ${pool.provider} is available right now: its upstream source lists none; " +
                "a turn is served as soon as one appears"
        } else {
            val names = members.joinToString(", ") { it.name }
            "no upstream of ${pool.provider} is up ($names): none passed its last health check; " +
                "a turn is served again as soon as one does"
        }
        return UpstreamRefusal(why, pool.recheckSeconds)
    }
}
