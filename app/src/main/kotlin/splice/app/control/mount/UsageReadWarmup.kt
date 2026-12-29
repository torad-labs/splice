// NEW: (ledger lines 495, 519) prepares each head's Usage reads at startup, a few cold scans at a time.
package splice.app.control.mount

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import splice.usage.UsageHead
import splice.usage.UsageHeads
import splice.usage.UsageReadPreparation
import splice.usage.economics.EconomicsRead
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.ProjectedPerfRowsSource
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

// why: each head reads its own files into its own caches, so heads scan side by side, and every head is ready about when
// the largest one is rather than after the sum of all of them (claude-splice took most of a 36 s
// scan while the others queued behind it). Three, not one per head: since 52fefeb63 a head's totals and window
// share one decode, which is what the single permit was holding back, and three bound the transient rows held at once.
private const val COLD_READS_AT_ONCE = 3

// why: the hours an hour-old read left unsettled grow with every turn since, and a heap left idle is paged out, so the
// first open after hours paid 6 to 15 s (measured live, Oct 12); a read every few minutes keeps both small and hot.
private const val KEEP_WARM_MS = 300_000L

// why: the console never asks further back on its own. Usage's week starts at local midnight six days back (usage.js
// slices()), which a fall-back day pushes to 7 days 59 minutes (23:59 on Nov 7, 2026 in Chicago), and two hours cover
// any zone's shift; Requests and the summary ask 7d. Warming from the oldest hourly total decoded every archive back to
// it at each start: after one start claudex read its requests 15.9 s after start and claude-splice
// 20.1 s, against 2 to 3.5 s for the other heads. The 24-hour default made a head without a week of totals load again
// on its first Usage open. An older ask still widens the window, through State.wanted.
private const val CONSOLE_WEEK_MS = (7L * 24 + 2) * 3_600_000L

/** Application-owned preparation changes only when readers may answer, never their stored facts or arithmetic. */
internal class UsageReadWarmup(
    private val scope: CoroutineScope,
    private val heads: UsageHeads,
    private val io: CoroutineDispatcher,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val ticker: Ticker = ProcessTicker(),
    /** Where each command's history being ready is said, with how long after start: the cold open's own timing. */
    private val log: LogSink? = null,
) : UsageReadPreparation {
    private val admission = Semaphore(COLD_READS_AT_ONCE)
    private val states = ConcurrentHashMap<String, State>()

    @Volatile private var startedMs = 0L

    /** Called by ApplicationStarted, not by the first Usage route. */
    fun start() {
        startedMs = clock()
        heads.all().forEach { prepare(it, null) }
        scope.launch(io) {
            while (ticker.awaitTick(KEEP_WARM_MS)) {
                Cancellables.runCatchingBestEffort { heads.all().forEach { keepWarm(it) } }.onFailure { failure ->
                    HandledFailures.record("usage_read_warmup.tick", failure)
                }
            }
        }
    }

    /** Reads a prepared head's hourly totals again, so the hours since the last read are held before anyone asks. It
     *  waits only for the totals' first read, never for the request window that loads after it: a tick in that window's
     *  load was skipped, so on a slow box the totals went a whole KEEP_WARM_MS unread (ColdUsageReadRouteTest, the
     *  8bcddc559 pre-push under build-gate memory pressure). The re-read is the store's own, safe beside the load. */
    private suspend fun keepWarm(head: UsageHead) {
        val state = states[head.key] ?: return
        if (synchronized(state) { !state.economicsReady }) return
        admission.withPermit {
            val read = Cancellables.runCatchingBestEffort { head.sinks.economics?.read() }
            HandledFailures.recordResult(
                read,
                "control.usage_read_warmup.keep_warm",
                log ?: LogSink(DaemonLog::write),
            )
        }
    }

    override fun economicsReady(head: UsageHead): Boolean = prepare(head, null)

    override fun requestsReady(head: UsageHead, sinceMs: Long): Boolean = prepare(head, sinceMs)

    private fun prepare(head: UsageHead, sinceMs: Long?): Boolean {
        val state = states.computeIfAbsent(head.key) { State() }
        return synchronized(state) {
            if (sinceMs != null) state.wanted = minOf(state.wanted ?: sinceMs, sinceMs)
            state.takeFailure(requests = sinceMs != null)?.let { throw it }
            // Hourly totals need only their own read: a person who opens Accounts first is not made to wait for the
            // request window the Requests page needs, which is warmed right after its own head's totals.
            val satisfied = satisfied(state, sinceMs)
            if (!satisfied && !state.loading) launch(head, state)
            satisfied && (sinceMs == null || !state.loading)
        }
    }

    private fun satisfied(state: State, sinceMs: Long?): Boolean {
        val ready = state.readySince
        return if (sinceMs == null) state.economicsReady else ready != null && sinceMs >= ready
    }

    private fun launch(head: UsageHead, state: State) {
        state.loading = true
        scope.launch(io) {
            try {
                // one turn at the permit for both: a head's request window starts on its own totals, never behind every
                // other head's, so its Requests is ready a whole totals read sooner
                admission.withPermit { loadTotals(head, state).onSuccess { loadWindow(head, state) } }
            } finally {
                synchronized(state) { state.loading = false }
            }
        }
    }

    private suspend fun loadTotals(head: UsageHead, state: State): Result<EconomicsRead?> {
        val context = currentCoroutineContext()
        val economics = Cancellables.runCatchingCancellable {
            context.ensureActive()
            head.sinks.economics?.read()
        }
        synchronized(state) {
            economics.fold(
                onSuccess = {
                    state.economicsReady = true
                    ready(head, "hourly totals")
                },
                onFailure = { failure -> state.totalsFailure = failure },
            )
        }
        return economics
    }

    /** The request window, read right after this head's hourly totals: it covers the console's week, and goes further
     *  back only once a page asks (State.wanted). */
    private suspend fun loadWindow(head: UsageHead, state: State) {
        val context = currentCoroutineContext()
        val loaded = Cancellables.runCatchingCancellable {
            context.ensureActive()
            val first = clock() - CONSOLE_WEEK_MS
            var since: Long
            do {
                context.ensureActive()
                since = synchronized(state) { minOf(first, state.wanted ?: first) }
                head.sinks.perfRows?.let { warm(it, since) }
                context.ensureActive()
            } while (synchronized(state) { state.wanted?.let { it < since } == true })
            since
        }
        synchronized(state) {
            loaded.fold(
                onSuccess = { since ->
                    state.readySince = minOf(state.readySince ?: since, since)
                    ready(head, "requests")
                },
                onFailure = { failure -> state.windowFailure = failure },
            )
        }
    }

    private fun ready(head: UsageHead, what: String) {
        // seconds to a tenth, as long scans are read off the daemon log: "12.3s"
        val after = (clock() - startedMs).milliseconds.toString(DurationUnit.SECONDS, 1)
        log?.invoke("[${LogSafe.str(head.key)}][usage] $what read $after after start\n")
    }

    /** Reads the window the way the turns route will: through its projection where the source keeps one, so the
     *  tier that route answers from is the one made ready, and the whole-row window only for sources with no other. */
    private fun warm(source: PerfRowsSource, sinceMs: Long) {
        if (source is ProjectedPerfRowsSource) {
            source.projected(sinceMs) { projection -> projection.window.rows.size }
        } else {
            source.window(sinceMs)
        }
    }

    private class State {
        var wanted: Long? = null
        var economicsReady = false
        var readySince: Long? = null
        var loading = false
        var totalsFailure: Throwable? = null
        var windowFailure: Throwable? = null

        /** What stopped the read a reader waits for, handed out once. A request window that failed is told to a reader
         *  of the requests only: the hourly totals beside it are ready. */
        fun takeFailure(requests: Boolean): Throwable? {
            val totals = totalsFailure
            totalsFailure = null
            if (totals != null || !requests) return totals
            return windowFailure.also { windowFailure = null }
        }
    }
}
