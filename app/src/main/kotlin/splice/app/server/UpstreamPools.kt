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
package splice.app.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.app.models.MemberModelPublication
import splice.app.models.MemberModelWatch
import splice.app.models.UpstreamMemberSnapshot
import splice.app.models.UpstreamModelProbe
import splice.app.models.UpstreamModelSnapshot
import splice.app.probe.MS_PER_SECOND
import splice.app.provider.local.JdkHealthHttp
import splice.core.pool.UpstreamDiff
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamPool
import splice.core.pool.UpstreamReadyEpoch
import splice.core.topology.ProviderConfig
import splice.core.topology.ServerProbe
import splice.core.topology.UpstreamConfig
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.models.list.ListedModel
import splice.models.list.ModelList
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.readiness.ReadinessReading
import splice.upstream.transport.LocalHttp
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.X509TrustManager

// why: eight slots let a batch of newly ready members list together without giving every member a blocking I/O worker.
// A model endpoint can hold its slot for the full probe timeout; health checks do not use these slots.
private const val MODEL_PROBE_LANES = 8

/** The headers a request the daemon itself makes of a provider's server carries (a health check, an OpenAI-style
 *  client's request relayed as sent), read at each request: the provider's static headers and the key its turns
 *  send, so a server behind a gateway answers it as it answers a turn, and a key changed since boot is the one
 *  sent. */
internal fun interface ServerHeaders {
    fun now(): Map<String, String>
}

/** Binds the current request headers to a reusable probe client. */
internal fun interface HealthHttp {
    fun with(headers: Map<String, String>): LocalHttp
}

/** The client one pool's checks ask its servers through: trusting [trust], what a turn of its provider trusts, with
 *  each request's headers due within [timeout]. */
internal fun interface CheckHttp {
    fun of(trust: X509TrustManager, timeout: Duration): HealthHttp
}

internal class UpstreamPools(
    /** The daemon's own scope, which its stop cancels: the check loops end with it. */
    private val scope: CoroutineScope,
    private val log: LogSink,
    private val http: CheckHttp = CheckHttp { trust, timeout -> JdkHealthHttp(trust, timeout) },
    private val dispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
    private val ticker: Ticker = ProcessTicker(),
    private val modelTicker: Ticker = ProcessTicker(),
    private val modelDispatcher: CoroutineDispatcher = ProcessDispatchers().io().limitedParallelism(MODEL_PROBE_LANES),
) {
    private val pools = ConcurrentHashMap<String, UpstreamPool>()
    private val modelRevision = MutableStateFlow(0L)

    /** A coalescing notice to reread [modelSnapshot]; the flow owns no model facts. */
    val modelChanges = modelRevision.asStateFlow()

    // The native endpoint and its pool are registered by the same canonical provider build.
    val nativeChat = NativeChatProviders()

    // The most turns each server of a pool takes at once, server mode's `inflight_per_upstream` (#791): 0, any number.
    @Volatile
    private var each = 0
    private val order = ConcurrentHashMap<String, Int>()
    private val carried = ConcurrentHashMap<String, ServerHeaders>()

    @Volatile
    private var checks = PoolCheck.Plan(http, log)

    // The providers on one base_url that `[server.probe] single_url` names (#791): each is a pool of that one server.
    @Volatile
    private var singles = emptySet<String>()

    // Providers whose servers come from `[server.upstreams.<provider>]` at runtime; always given a pool even when empty.
    @Volatile
    private var dynamicProviders = emptySet<String>()

    // Guards the pool registry and directory reconciliation. Each pool guards its own member publications.
    private val watchLock = Any()
    private val watchedByProvider = HashMap<String, Watched>()
    private val pendingUpstreams = HashMap<String, List<UpstreamConfig>>()

    /** Set before any pool is made. Without this, a pool checks `/health` and starts each server up, and a provider on
     *  one base_url has no pool. [dynamic] names providers backed by `[server.upstreams.<provider>]`. */
    fun configure(probe: ServerProbe, configDir: Path?, dynamic: Set<String> = emptySet()) {
        checks = PoolCheck.Plan(http, log, probe, configDir)
        singles = probe.singleUrl.toSet()
        dynamicProviders = dynamic.toSet()
    }

    /** Each server of every pool made from now takes at most [most] turns at once, server mode's
     *  `inflight_per_upstream` (#791). The daemon says it as it wires server mode, before any head, and so before any
     *  pool, is built: a pool holds its cap from its first turn, whoever sends it. */
    fun capEach(most: Int) {
        each = most
    }

    /** The pool of the provider [key], or null when it lists no upstreams, `single_url` does not name it, and no
     *  dynamic upstream source backs it. The first call for a provider makes its pool and starts its checks: a health
     *  check carries [headers], and a completion probe asks [ready], its dialect's question. A provider on one
     *  base_url that `single_url` names is a pool of that one server, named by the provider's key, so the probe holds
     *  it out and its turns are refused as a pool's are. With a pool or without, the provider's requests carry the
     *  headers of the last call from then. */
    fun of(key: String, provider: ProviderConfig, ready: PoolReadiness, headers: ServerHeaders): UpstreamPool? {
        carried[key] = headers
        val dynamic = key in dynamicProviders
        val single = !dynamic && key in singles && provider.baseUrl.isNotBlank()
        val one = UpstreamConfig(key, provider.baseUrl)
        val servers = provider.upstreams.ifEmpty { listOfNotNull(one.takeIf { single }) }
        if (servers.isEmpty() && !dynamic) return null
        return pools.computeIfAbsent(key) {
            order[key] = order.size
            val plan = checks
            val trust = plan.trust(key, provider)
            val check = plan.of(provider, headers, ready, trust)
            val pool = UpstreamPool(
                key,
                servers,
                log,
                cap = each,
                startHealthy = check.startHealthy,
                allowUnhealthyFallback = check is PoolCheck.Health,
                recheckSeconds = (check.everyMs / MS_PER_SECOND).coerceAtLeast(1),
            )
            val models = if (provider.discovery.disabledByExclude) {
                null
            } else {
                UpstreamModelProbe(
                    provider,
                    ready,
                    trust,
                    http,
                    singleUrl = single && provider.upstreams.isEmpty(),
                )
            }
            registerWatch(key, Watched(pool, check, models))
            pool
        }
    }

    /** Replaces the live servers of [key]'s pool at runtime: cancels probes for removed/replaced addresses and starts
     *  probes immediately for newly added or re-addressed servers. If [key]'s pool is not built yet, holds [servers]
     *  so they apply the moment it is created. */
    fun update(key: String, servers: List<UpstreamConfig>): UpstreamDiff? = synchronized(watchLock) {
        val watched = watchedByProvider[key]
        if (watched == null) {
            pendingUpstreams[key] = servers.toList()
            return null
        }
        val diff = watched.pool.updateServers(servers)
        if (diff.changed) {
            reconcile(watched)
            if (key in dynamicProviders) modelRevision.update { it + 1 }
        }
        diff
    }

    private fun registerWatch(key: String, watched: Watched) {
        synchronized(watchLock) {
            watchedByProvider[key] = watched
            val pending = pendingUpstreams.remove(key)?.let(watched.pool::updateServers)
            reconcile(watched)
            val hasMembership = pending?.changed == true || watched.pool.upstreams.isNotEmpty()
            if (key in dynamicProviders && hasMembership) {
                modelRevision.update { it + 1 }
            }
        }
    }

    private fun reconcile(watched: Watched) = synchronized(watched.pool) {
        val active = watched.pool.probeStates.map { it.identity }
        (watched.members.keys - active.toSet()).forEach { watched.members.remove(it)?.cancel() }
        active.filterNot(watched.members::containsKey).forEach { identity ->
            val models = watched.models?.let { probe ->
                MemberModelWatch(
                    scope,
                    modelDispatcher,
                    identity,
                    probe,
                    modelTicker,
                    ModelPublication(watched, identity),
                )
            }
            val health = watch(watched, identity, waitFirst = false)
            watched.members[identity] = MemberWatch(health, models)
            models?.start()
            health.start()
        }
    }

    /** Current ordered pool model union and member health/model evidence, without upstream I/O. */
    fun modelSnapshot(key: String): UpstreamModelSnapshot? = synchronized(watchLock) {
        watchedByProvider[key]?.let(::snapshotOf)
    }

    private fun snapshotOf(watched: Watched): UpstreamModelSnapshot = synchronized(watched.pool) {
        val members = watched.pool.probeStates.map { state ->
            val models = watched.members[state.identity]?.models?.current(state.readyEpoch)
            UpstreamMemberSnapshot(state, models)
        }
        UpstreamModelSnapshot(members)
    }

    /** The pool of the provider [key], when one was built. */
    fun named(key: String): UpstreamPool? = pools[key]

    /** What a request to the provider [key] carries now; nothing for a provider no chat head was built for. */
    fun headers(key: String): Map<String, String> = carried[key]?.now().orEmpty()

    /** Every pool, in the order they were made. */
    fun all(): List<UpstreamPool> = pools.values.sortedBy { order[it.provider] }

    /** One server's loop: a check at once (or, for a loop started again, one interval later), then one every
     *  interval. A loop that died of a failure no check expects would leave its server's reading frozen, up or down,
     *  so the server reads down from then and the loop is started again: supervision owns that class, as in
     *  LocalRuntimeWatch, and the daemon's stop, which cancels the scope, restarts nothing. */
    private fun watch(watched: Watched, upstream: UpstreamIdentity, waitFirst: Boolean): Job {
        val everyMs = watched.check.everyMs
        val loop = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            if (waitFirst && !ticker.awaitTick(everyMs)) return@launch
            while (isActive) {
                ask(watched, upstream)
                if (!ticker.awaitTick(everyMs)) return@launch
            }
        }
        loop.invokeOnCompletion { cause ->
            if (cause == null || cause is CancellationException) return@invokeOnCompletion
            val why = "its health check stopped (${SafeFailureText.render(cause)})"
            watched.pool.checked(upstream, healthy = false, said = why)
            if (scope.isActive) restartWatch(watched, upstream, loop)
        }
        return loop
    }

    private fun restartWatch(watched: Watched, upstream: UpstreamIdentity, died: Job) {
        synchronized(watched.pool) {
            val member = watched.members[upstream] ?: return
            if (member.health !== died) return
            val health = watch(watched, upstream, waitFirst = true)
            member.health = health
            health.start()
        }
    }

    /** One check of [upstream]. A check that could not be made is read as one that failed. */
    private suspend fun ask(watched: Watched, upstream: UpstreamIdentity) {
        val reading = Cancellables.runCatchingCancellable { watched.check.ask(upstream.config) }.fold(
            onSuccess = { it },
            onFailure = { ReadinessReading(false, "the check failed: ${SafeFailureText.render(it)}") },
        )
        watched.pool.checked(upstream, reading.ready, reading.said)
    }

    private inner class ModelPublication(
        private val watched: Watched,
        private val identity: UpstreamIdentity,
    ) : MemberModelPublication {
        private val dynamic get() = watched.pool.provider in dynamicProviders

        override fun roster(epoch: UpstreamReadyEpoch, models: List<ListedModel>?) {
            val changed = synchronized(watched.pool) {
                val member = watched.members[identity] ?: return
                // A health check or a refused lease can end an epoch while a sample is in flight.
                if (!identity.isReady(epoch)) return
                val before = if (dynamic) usableRows() else null
                checkNotNull(member.models).record(epoch, models)
                before != null && before != usableRows()
            }
            if (changed) modelRevision.update { it + 1 }
        }

        override fun epochInvalidated() {
            // Retirement is already signaled by the directory change; only a retained member can lose readiness.
            if (dynamic && watched.pool.probeStates.any { it.identity === identity }) modelRevision.update { it + 1 }
        }

        // Compare the actual ordered union: an earlier row can shadow another member's row of the same ID.
        private fun usableRows() = ModelList.discoveryModels(snapshotOf(watched).models)
    }

    /** One pool, and how its servers are checked. */
    private data class Watched(val pool: UpstreamPool, val check: PoolCheck, val models: UpstreamModelProbe?) {
        // Read and written under the pool monitor, the same lock that guards checked-ready epochs.
        val members = HashMap<UpstreamIdentity, MemberWatch>()
    }

    private class MemberWatch(var health: Job, val models: MemberModelWatch?) {
        fun cancel() {
            health.cancel()
            models?.cancel()
        }
    }
}
