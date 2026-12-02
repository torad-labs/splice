// NEW: keeps a head's quota windows fresh from its provider's usage endpoint: one probe at boot,
// then one every few minutes for the daemon's life. Runs on the daemon's own probe scope so
// Daemon.stop() ends it with everything else. A failing endpoint is logged once, then silence
// until it recovers — the bars simply keep the last snapshot.
//
// A probe that cannot reach the endpoint retries after 10 s, doubling up to the interval; an HTTP
// refusal is an answer and waits the full interval, except a 429, which doubles the gap between
// reads (QuotaReadGap). The daemon starts at boot before
// the network is up, so its first probe is refused; waiting the whole interval after that left the
// GPT head with no 7d bar for five minutes after every reboot (2026-10-01, 2026-10-03).
package splice.usage.quota

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.usage.QuotaSnapshot
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.util.concurrent.atomic.AtomicBoolean

/** Where a fresh snapshot goes: app binds it to the head's QuotaTracker (features/turns), so the poller
 *  records without reaching into another capability. */
public fun interface QuotaSnapshotSink {
    /** A reading, or the provider's answer that it has none ([QuotaSnapshot.answeredEmpty]). */
    public fun record(snapshot: QuotaSnapshot)
}

public class QuotaPoller(
    private val scope: CoroutineScope,
    private val head: String,
    private val probe: QuotaProbe,
    private val sink: QuotaSnapshotSink,
    private val log: LogSink,
    private val cadence: QuotaCadence = QuotaCadence(),
    private val clocks: QuotaClocks = QuotaClocks(),
) {
    private val failureLogged = AtomicBoolean(false)
    private val firstLogged = AtomicBoolean(false)
    private val emptyLogged = AtomicBoolean(false)
    private val lifecycle = Any()

    @Volatile private var job: Job? = null

    @Volatile private var stopped = false
    private val restartTimes = ArrayDeque<Long>()
    private val admission = Mutex()

    @Volatile private var completedAttempts = 0L

    private var lastSnapshot: QuotaSnapshot? = null
    private var lastProbeAtMs: Long? = null
    private var lastAnswered = true
    private val gap = QuotaReadGap(cadence)
    private var reuseMs = gap.floorMs()

    /** Refresh without a turn. Concurrent opens share the active read, and reuse never changes observation time. */
    public suspend fun probeNow(): QuotaSnapshot? {
        val observedAttempt = completedAttempts
        return admission.withLock {
            if (observedAttempt == completedAttempts && !insideFloor()) attempt()
            lastSnapshot
        }
    }

    /** One reading now, past the floor between reads: the person just reset this login's limits at its provider, and
     *  the floor would keep the turns that reset frees waiting up to two minutes more (Nov 13, 2026). The new reading,
     *  or null when the provider gave none. */
    public suspend fun readNow(): QuotaSnapshot? = admission.withLock {
        val before = lastSnapshot
        attempt()
        lastSnapshot?.takeIf { it !== before }
    }

    private fun insideFloor(): Boolean =
        lastProbeAtMs?.let { clocks.elapsedSince(it) < reuseMs } == true

    public fun start(): Job {
        synchronized(lifecycle) {
            val existing = job
            if (existing != null) return existing
            stopped = false
            return launchSupervised()
        }
    }

    public fun stop() {
        synchronized(lifecycle) {
            stopped = true
            job?.cancel()
            job = null
        }
    }

    private fun launchSupervised(): Job {
        val launched = scope.launch {
            var failures = 0
            while (isActive) {
                failures = if (pollOnce()) 0 else failures + 1
                if (!cadence.awaitNext(failures)) return@launch
            }
        }
        job = launched
        launched.invokeOnCompletion { cause -> superviseCompletion(launched, cause) }
        return launched
    }

    private fun superviseCompletion(launched: Job, cause: Throwable?) {
        if (cause == null || cause is kotlinx.coroutines.CancellationException) return
        val n = synchronized(lifecycle) {
            if (stopped || job !== launched) return
            recordRestart()
        }
        // Every value in a quota log line goes through LogSafe (kt-log-escapes-caller-input): the failure
        // text and the vendor's plan name arrive from outside, and a newline in either would forge a line.
        val why = SafeFailureText.render(cause)
        if (n <= MAX_RESTARTS) {
            val restarts = "$n/$MAX_RESTARTS"
            log(
                "[${LogSafe.str(head)}][quota] loop died: ${LogSafe.str(why)}; " +
                    "restarting (${LogSafe.str(restarts)})\n",
            )
            synchronized(lifecycle) {
                if (!stopped && job === launched) launchSupervised()
            }
        } else {
            val budget = "$MAX_RESTARTS in ${RESTART_WINDOW_MS / MS_PER_MIN}m"
            log(
                "[${LogSafe.str(head)}][quota] loop died: ${LogSafe.str(why)}; restart budget exhausted " +
                    "(${LogSafe.str(budget)}); probe permanently down\n",
            )
        }
    }

    private fun recordRestart(): Int = synchronized(restartTimes) {
        val now = clocks.now()
        while (restartTimes.isNotEmpty() && now - restartTimes.first() > RESTART_WINDOW_MS) {
            restartTimes.removeFirst()
        }
        restartTimes.addLast(now)
        restartTimes.size
    }

    /** True when the endpoint answered, an HTTP refusal included, so only an unreachable endpoint is retried
     *  early: a 429 asks for less traffic and a 401 does not heal in seconds. */
    internal suspend fun pollOnce(): Boolean {
        val observedAttempt = completedAttempts
        return admission.withLock {
            // Unreachable endpoints retain boot retries. A tick waiting on an active attempt shares its
            // result, including failures; answers and HTTP refusals also share the page-open floor.
            when {
                observedAttempt != completedAttempts -> lastAnswered
                lastAnswered && insideFloor() -> lastAnswered
                else -> attempt()
            }
        }
    }

    private suspend fun attempt(): Boolean {
        val quietForMs = lastProbeAtMs?.let { clocks.elapsedSince(it) }
        // A timeout the probe raised itself is a failed read; the same exception from a cancelled poller is not.
        val result = try {
            Cancellables.runCatchingBestEffort { probe.probe() }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure<QuotaSnapshot?>(timeout)
        }
        result
            .onSuccess { snapshot -> snapshot?.let(::accept) }
            .onFailure { failure ->
                if (failureLogged.compareAndSet(false, true)) {
                    val why = QuotaFailureDiagnostic.describe(failure)
                    log(
                        "[${LogSafe.str(head)}][quota] usage probe failed (${LogSafe.str(why)}); " +
                            "bars keep the last snapshot until it is 15 minutes old\n",
                    )
                }
            }
        // The floor starts when the read completes, so waiters share even a slow provider answer.
        lastProbeAtMs = clocks.mark()
        // A login splice cannot read at all is an answer too: retrying it in seconds would not change it.
        val failure = result.exceptionOrNull()
        lastAnswered = result.isSuccess || failure is QuotaEndpointRefused || failure is QuotaUnreadable
        reuseMs = gap.after(failure, quietForMs)
        completedAttempts++
        return lastAnswered
    }

    private fun accept(snapshot: QuotaSnapshot) {
        sink.record(snapshot)
        if (snapshot.answeredEmpty) {
            lastSnapshot = snapshot
            failureLogged.set(false)
            if (emptyLogged.compareAndSet(false, true)) {
                log("[${LogSafe.str(head)}][quota] the usage endpoint answered with no usage for this account\n")
            }
            return
        }
        emptyLogged.set(false)
        lastSnapshot = snapshot
        failureLogged.set(false)
        if (firstLogged.compareAndSet(false, true)) {
            val five = snapshot.fiveHour?.let { "5h ${it.usedPercent.toInt()}%" } ?: "5h n/a"
            val seven = snapshot.sevenDay?.let { "7d ${it.usedPercent.toInt()}%" } ?: "7d n/a"
            val plan = snapshot.plan?.let { " (plan $it)" }.orEmpty()
            log("[${LogSafe.str(head)}][quota] ${LogSafe.str(five)}, ${LogSafe.str(seven)}${LogSafe.str(plan)}\n")
        }
    }
}

private const val MAX_RESTARTS = 5
private const val RESTART_WINDOW_MS = 600_000L
private const val MS_PER_MIN = 60_000L
