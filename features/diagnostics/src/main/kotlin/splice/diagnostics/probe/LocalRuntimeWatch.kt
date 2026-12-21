// NEW: V4-417. Whether each local head's runtime answers, kept by the daemon from a background probe
// so /health and the heads route can say it without ever waiting on one. V4-415 asked the runtimes
// only from `splice status`; the console and /health read a head as ready or OK while its runtime was
// silent (found at f7f1e9308), because the daemon held no answer to give.
//
// Mirrors TurnPathProbeLoop's tick-loop idiom. The probe itself is LocalRuntimeReach, the one the CLI
// asks with: it bounds each runtime's wait, so a tick is at most that long and a wedged runtime reads
// as silent instead of stalling the loop. A reader gets the last answer, or nothing.
//
// NOTHING IS CLAIMED WHAT WAS NOT MEASURED. Until the first tick lands, and once the loop has died,
// [notAnswering] is empty and [unread] names every local head, so the console reads them as checking,
// never as ready (Models showed a down runtime Ready before the first tick). A dead loop that froze its
// last answer would keep calling a recovered runtime silent (or a dead one fine), so a death drops the
// answer and the loop is started again one interval later.
//
// THE GATEWAY'S RUNTIMES TOO (Dec 15, 2026). The gateway serves every provider, and keeps a provider's rows under its
// books key (BooksKeys): the head's key when a head of the provider's own name runs it, the provider's otherwise. The
// watch refreshed heads alone, so a local provider with no head, or whose head goes by another name, kept the window
// its runtime served at boot on the door and in Claude Desktop's list. Such a provider is probed and refreshed here
// under its books key as well. What a runtime reads as for the console and /health is still kept for heads alone.
package splice.diagnostics.probe

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.topology.gateway.GatewayProviderRoute
import splice.core.topology.gateway.HeadFallbacks
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.transport.LocalRuntimeTiming
import java.util.concurrent.atomic.AtomicReference

/** What the watch does for each local runtime that answers: re-read the window it serves (#399), under the key the
 *  head or the gateway's provider keeps its rows by, as [selection] serves it. [round] shares replies across every
 *  head and provider that points at the same runtime within one tick. */
public fun interface LocalWindowRefresh {
    public fun refresh(key: String, selection: ServingSelection, provider: ProviderConfig, round: LocalProbeRound)
}

public class LocalRuntimeWatch(
    private val topology: Topology,
    private val log: LogSink,
    private val windows: LocalWindowRefresh = LocalWindowRefresh { _, _, _, _ -> },
    private val reach: LocalRuntimeReach = LocalRuntimeReach(),
    private val intervalMs: Long = LocalRuntimeTiming().watchIntervalMs(),
    // The blocking probe rides the injected dispatcher and the cadence the injected ticker, as in
    // TurnPathProbeLoop (HD-19); both default to the values the composition root would have chosen.
    private val dispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
    private val ticker: Ticker = ProcessTicker(),
) {
    private val silent = AtomicReference<Map<String, String>?>(null)

    /** The heads whose runtime is watched: a head on a pool provider (`[server.upstreams]`) has no one runtime. */
    private val heads: Map<String, HeadConfig> =
        topology.heads.filterValues { it.provider !in topology.server.upstreams }

    /** The local providers the gateway keeps under a key no head here has, by that key: one with no head, or one
     *  whose head goes by another name. A head of the provider's own name shares its key, and its refresh is the
     *  provider's. */
    private val served: Map<String, GatewayProviderRoute> = BooksKeys(topology).let { keys ->
        HeadFallbacks(topology).routes()
            .filter { (name, route) -> route.provider.isLocal && name !in topology.server.upstreams }
            .mapKeys { (name, _) -> keys.forProvider(name) }
            .filterKeys { it !in heads }
    }

    // The scope the loop runs in, kept so a loop that died is started again in it.
    @Volatile
    private var scope: CoroutineScope? = null

    // True from a death until the next tick lands, so a loop that keeps dying says so once, not every interval.
    @Volatile
    private var dead = false

    // #703: remote `local = true` runtimes outside loopback are probed every 60 s instead of every 5 s.
    private val remoteEveryTicks: Long = (REMOTE_WATCH_INTERVAL_MS / intervalMs.coerceAtLeast(1L)).coerceAtLeast(1L)

    @Volatile
    private var ticks = 0L

    /** Head key to the endpoint (`:8099`) of each local head whose runtime did not answer at the last
     *  probe. Empty before the first probe lands and after the watch died: no claim either way. */
    public fun notAnswering(): Map<String, String> = silent.get().orEmpty()

    /** The local heads with no reading: every one before the first probe lands and after the watch died, none
     *  otherwise. A reader shows these as checking, never as answering or not. */
    public fun unread(): Set<String> {
        if (silent.get() != null) return emptySet()
        return heads.filterValues { topology.providers[it.provider]?.isLocal == true }.keys
    }

    public fun start(scope: CoroutineScope): Job {
        this.scope = scope
        return launchLoop(scope, waitFirst = false)
    }

    private fun launchLoop(scope: CoroutineScope, waitFirst: Boolean): Job {
        val launched = scope.launch(dispatcher) {
            if (waitFirst && !ticker.awaitTick(intervalMs)) return@launch
            while (isActive) {
                // Probed at once, unlike TurnPathProbeLoop: a runtime is not a port this daemon is
                // still binding, so t=0 is not a false alarm, and an operator who opens Fleet in the
                // first seconds would otherwise read every silent runtime as fine.
                tick()
                if (!ticker.awaitTick(intervalMs)) return@launch
            }
        }
        return supervise(launched)
    }

    /** A dead probe stops claiming: its last answer would go stale in either direction, so the held
     *  answer is dropped, the loss said once, and the loop started again one interval later in the scope
     *  [start] was given. Cancellation is an orderly shutdown and says nothing.
     *  Supervision, not a broad catch in the loop, owns the unknown-throwable class (the sanctioned
     *  seam, as in TurnPathProbeLoop.supervise). Internal so the test drives the shipped handler. */
    internal fun supervise(job: Job): Job {
        job.invokeOnCompletion { cause ->
            if (cause == null || cause is CancellationException) return@invokeOnCompletion
            silent.set(null)
            ticks = 0L
            if (!dead) {
                log(
                    "[daemon] LOCAL RUNTIME WATCH DIED (${LogSafe.str(cause.toString())}); local runtimes read as " +
                        "checking until it answers again, restarting every " +
                        "${LogSafe.str((intervalMs / MS_PER_SECOND).toString())}s.\n",
                )
            }
            dead = true
            scope?.takeIf { it.isActive }?.let { launchLoop(it, waitFirst = true) }
        }
        return job
    }

    /** A runtime that answers is asked again what it serves, so a runtime that came up after the daemon, or
     *  loaded a model since boot, moves its head's window, and the gateway's provider's, instead of keeping the boot
     *  answer (#399). Remote `local = true` runtimes refresh only on remote ticks (#703). */
    private fun refreshAnswering(silentNow: Map<String, String>, includeRemote: Boolean) {
        val tick = RefreshTick(silentNow, includeRemote)
        heads.forEach { (key, head) ->
            val provider = topology.providers[head.provider]?.takeIf { it.isLocal } ?: return@forEach
            refreshDue(key, head.servedOn(provider), provider, tick)
        }
        served.forEach { (key, route) ->
            refreshDue(key, route.selection, route.provider, tick)
        }
    }

    private fun refreshDue(key: String, selection: ServingSelection, provider: ProviderConfig, tick: RefreshTick) {
        val due = tick.includeRemote || reach.isLoopback(provider.baseUrl)
        if (due && key !in tick.silentNow) windows.refresh(key, selection, provider, tick.round)
    }

    private data class RefreshTick(
        val silentNow: Map<String, String>,
        val includeRemote: Boolean,
        val round: LocalProbeRound = LocalProbeRound(),
    )

    /** One probe of every local runtime, then a line for each runtime that changed. Exposed for tests,
     *  which drive ticks directly instead of waiting on the loop. */
    internal fun tick() {
        val includeRemote = ticks % remoteEveryTicks == 0L
        ticks++
        val ofHeadKeys = heads.mapNotNull { (key, head) -> topology.providers[head.provider]?.let { key to it } }
        val runtimes = ofHeadKeys.toMap() + served.mapValues { it.value.provider }
        val probed = reach.notAnswering(runtimes, includeRemote = includeRemote)
        val ofHeads = probed.filterKeys { it in heads }
        val now = if (includeRemote) ofHeads else mergeUnprobedRemote(ofHeads, silent.get().orEmpty())
        val before = silent.getAndSet(now).orEmpty()
        if (dead) log("[daemon] local runtime watch running again.\n")
        dead = false
        refreshAnswering(probed + now, includeRemote)
        now.filterKeys { it !in before }.forEach { (head, endpoint) ->
            log(
                "[${LogSafe.str(
                    head,
                )}] runtime not answering on ${LogSafe.str(endpoint)}; the console reads the head as down.\n",
            )
        }
        before.filterKeys { it !in now }.forEach { (head, endpoint) ->
            log("[${LogSafe.str(head)}] runtime answering again on ${LogSafe.str(endpoint)}.\n")
        }
    }

    private fun mergeUnprobedRemote(
        probed: Map<String, String>,
        previous: Map<String, String>,
    ): Map<String, String> = probed + previous.filterKeys { key ->
        val provider = heads[key]?.let { topology.providers[it.provider] }
        provider != null && provider.isLocal && !reach.isLoopback(provider.baseUrl)
    }
}

// #703: remote `local = true` runtimes (outside loopback) are probed once a minute instead of every 5 s.
private const val REMOTE_WATCH_INTERVAL_MS = 60_000L

// why: the restart line names the interval in seconds, the unit a person reads it in.
public const val MS_PER_SECOND: Long = 1_000L
