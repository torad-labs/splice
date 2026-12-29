// NEW: server mode (docs/specs/server-mode.md, F4). The daemon's pools: one for each provider that lists
// `[[providers.<p>.upstreams]]`, made the first time a head of that provider is built and kept for the daemon's life,
// so every head of the provider balances over the same servers and a head rebuilt while the daemon runs keeps what the
// pool knows. Making a pool starts its checks: each server is asked at once and then at the check's interval, on its
// own loop, so one server that hangs holds up no other's reading. What a check asks is `[server.probe]`'s (PoolCheck):
// `/health` every `health_seconds` by default, or a real completion every `every_seconds`, either through one client
// of the pool's that trusts what its provider's turns trust and is bounded over the whole answer. The interval is also
// the `Retry-After` of a turn refused while none is up: about when each server will have been asked again.
// A provider on one base_url that `[server.probe] single_url` names is made a pool of that one server (#791), so the
// same probe holds it out until it passes and a turn for it is refused while it is down, as a pool's is.
//
// It also keeps, for every provider a chat head was built for, pool or not, the headers the daemon's own requests to
// that provider's server carry: server mode relays an OpenAI-style client's requests with them (F4, openai-route).
package splice.server.pool

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import splice.core.model.ModelCatalog
import splice.core.pool.UpstreamDiff
import splice.core.pool.UpstreamPool
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.server.pool.PoolMemberObservations.Watched
import splice.server.relay.ChatEndpoint
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.transport.HealthHttp
import splice.upstream.transport.JdkHealthHttp
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.X509TrustManager

// why: eight slots let a batch of newly ready members list together without giving every member a blocking I/O worker.
// A model endpoint can hold its slot for the full probe timeout; health checks do not use these slots.
private const val MODEL_PROBE_LANES = 8

/** The headers a request the daemon itself makes of a provider's server carries (a health check, an OpenAI-style
 *  client's request relayed as sent), read at each request: the provider's static headers and the key its turns
 *  send, so a server behind a gateway answers it as it answers a turn, and a key changed since boot is the one
 *  sent. */
public fun interface ServerHeaders {
    public fun now(): Map<String, String>
}

/** The client one pool's checks ask its servers through: trusting [trust], what a turn of its provider trusts, with
 *  each request's headers due within [timeout]. */
public fun interface CheckHttp {
    public fun of(trust: X509TrustManager, timeout: Duration): HealthHttp
}

public class UpstreamPools(
    /** The daemon's own scope, which its stop cancels: the check loops end with it. */
    scope: CoroutineScope,
    private val log: LogSink,
    private val http: CheckHttp = CheckHttp { trust, timeout -> JdkHealthHttp(trust, timeout) },
    dispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
    ticker: Ticker = ProcessTicker(),
    modelTicker: Ticker = ProcessTicker(),
    modelDispatcher: CoroutineDispatcher = ProcessDispatchers().io().limitedParallelism(MODEL_PROBE_LANES),
) {
    private val pools = ConcurrentHashMap<String, UpstreamPool>()
    private val observations = PoolMemberObservations(scope, dispatcher, ticker, modelDispatcher, modelTicker)

    /** A coalescing notice to reread [modelSnapshot]; the flow owns no model facts. */
    public val modelChanges: StateFlow<Long> = observations.changes

    // The native endpoint and its pool are registered by the same canonical provider build.
    public val nativeChat: NativeChatProviders = NativeChatProviders()

    // The most turns each server of a pool takes at once, server mode's `inflight_per_upstream` (#791): 0, any number.
    // Read and set under [watchLock], so a pool being made and a cap being named never miss each other.
    private var each = 0
    private val order = ConcurrentHashMap<String, Int>()
    private val carried = ConcurrentHashMap<String, ServerHeaders>()

    @Volatile
    private var checks = PoolCheck.Plan(http, log)

    // The providers on one base_url that `[server.probe] single_url` names (#791): each is a pool of that one server.
    @Volatile
    private var singles = emptySet<String>()

    // Guards the making of pools, their cap and directory reconciliation. Each pool guards its own member publications.
    private val watchLock = Any()
    private val watchedByProvider = HashMap<String, Watched>()
    private val pendingUpstreams = HashMap<String, List<UpstreamConfig>>()

    /** Set before any pool is made. Without this, a pool checks `/health` and starts each server up, and a provider on
     *  one base_url has no pool. [dynamic] names providers backed by `[server.upstreams.<provider>]`. */
    public fun configure(probe: ServerProbe, configDir: Path?, dynamic: Set<String> = emptySet()) {
        checks = PoolCheck.Plan(http, log, probe, configDir)
        singles = probe.singleUrl.toSet()
        observations.configureDirectoryProviders(dynamic)
    }

    /** Each server of every pool takes at most [most] turns at once from now, 0 any number: server mode's
     *  `inflight_per_upstream` (#791). The daemon says it as it wires server mode, before any head, and so before any
     *  pool, is built, so a pool holds its cap from its first turn, whoever sends it; and again at a live start, whose
     *  cap the pools already made take too. */
    public fun capEach(most: Int): Unit = synchronized(watchLock) {
        each = most
        pools.values.forEach { it.capEach(most) }
    }

    /** The pool of the provider [key], or null when it lists no upstreams, `single_url` does not name it, and no
     *  dynamic upstream source backs it. The first call for a provider makes its pool and starts its checks: a health
     *  check carries [headers], and a completion probe asks [ready], its dialect's question. A provider on one
     *  base_url that `single_url` names is a pool of that one server, named by the provider's key, so the probe holds
     *  it out and its turns are refused as a pool's are. With a pool or without, the provider's requests carry the
     *  headers of the last call from then. */
    public fun of(key: String, provider: ProviderConfig, ready: PoolReadiness, headers: ServerHeaders): UpstreamPool? {
        carried[key] = headers
        val dynamic = observations.isDirectoryBacked(key)
        val single = !dynamic && key in singles && provider.baseUrl.isNotBlank()
        val one = UpstreamConfig(key, provider.baseUrl)
        val servers = provider.upstreams.ifEmpty { listOfNotNull(one.takeIf { single }) }
        if (servers.isEmpty() && !dynamic) return null
        pools[key]?.let { return it }
        // The provider's trust is read from disk, so before the lock.
        val plan = checks
        val trust = plan.trust(key, provider)
        val check = plan.of(provider, headers, ready, trust)
        val models = if (provider.discovery.disabledByExclude) {
            null
        } else {
            UpstreamModelProbe(provider, ready, trust, http, singleUrl = single && provider.upstreams.isEmpty())
        }
        return synchronized(watchLock) {
            pools.getOrPut(key) {
                order[key] = order.size
                val pool = UpstreamPool(
                    key,
                    servers,
                    log,
                    cap = each,
                    startHealthy = check.startHealthy,
                    allowUnhealthyFallback = check is PoolCheck.Health,
                    recheckSeconds = TimeUnit.MILLISECONDS.toSeconds(check.everyMs).coerceAtLeast(1),
                )
                registerWatch(key, observations.Watched(pool, check, models))
                pool
            }
        }
    }

    /** Replaces the live servers of [key]'s pool at runtime: cancels probes for removed/replaced addresses and starts
     *  probes immediately for newly added or re-addressed servers. If [key]'s pool is not built yet, holds [servers]
     *  so they apply the moment it is created. */
    public fun update(key: String, servers: List<UpstreamConfig>): UpstreamDiff? = synchronized(watchLock) {
        val watched = watchedByProvider[key]
        if (watched == null) {
            pendingUpstreams[key] = servers.toList()
            return null
        }
        val diff = watched.pool.updateServers(servers)
        if (diff.changed) {
            watched.reconcile()
            watched.membershipChanged()
        }
        diff
    }

    private fun registerWatch(key: String, watched: Watched) {
        synchronized(watchLock) {
            watchedByProvider[key] = watched
            val pending = pendingUpstreams.remove(key)?.let(watched.pool::updateServers)
            watched.reconcile()
            val hasMembership = pending?.changed == true || watched.pool.upstreams.isNotEmpty()
            if (hasMembership) watched.membershipChanged()
        }
    }

    /** Current ordered pool model union and member health/model evidence, without upstream I/O. */
    public fun modelSnapshot(key: String): UpstreamModelSnapshot? = synchronized(watchLock) {
        watchedByProvider[key]?.snapshot()
    }

    /** The pool of the provider [key], when one was built. */
    public fun named(key: String): UpstreamPool? = pools[key]

    /** What a request to the provider [key] carries now; nothing for a provider no chat head was built for. */
    public fun headers(key: String): Map<String, String> = carried[key]?.now().orEmpty()

    /** Every pool, in the order they were made. */
    public fun all(): List<UpstreamPool> = pools.values.sortedBy { order[it.provider] }
}

/** The provider's native endpoint, paired with the same live model catalog its runtime reads. */
public data class NativeChatProvider(public val endpoint: ChatEndpoint, public val catalog: ModelCatalog)

public class NativeChatProviders {
    private val providers = ConcurrentHashMap<String, NativeChatProvider>()

    public fun register(key: String, provider: NativeChatProvider) {
        providers[key] = provider
    }

    public operator fun get(key: String): NativeChatProvider? = providers[key]
}
