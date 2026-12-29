// NEW: V4-220 item 6 (2026-09-25) — a restart the daemon takes on itself waits for a compaction in
// flight, as `splice restart` does from the CLI (V4-216, CompactionWait).
//
// POST /api/daemon/restart went straight into the 45 s drain, so the console's restart button cut the
// one turn a restart must not cut: a compaction runs for minutes, up to the daemon's own whole-turn cap, and
// the daemon keeps the answer for a client that retries it only once it has finished.
// This is the SAME wait the CLI runs — CompactionWait, over the daemon's own gates instead of
// /api/heads — held in ONE place so every restart the daemon itself takes on (the console's button,
// an add's save) goes through it and none goes around it. The daemon keeps serving while it waits, no
// head closes admission, ordinary turns never hold it, and `now` skips it.
package splice.lifecycle.restart

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.lifecycle.upgrade.CompactionSlot
import splice.lifecycle.upgrade.CompactionWait
import splice.lifecycle.upgrade.CompactionWaitMode
import splice.lifecycle.upgrade.INFLIGHT_POLL_MS
import splice.lifecycle.upgrade.InflightRead
import splice.lifecycle.upgrade.UpgradeInflight

/** Every compaction the daemon's heads hold a gate slot for right now (V4-213's live rows). */
public fun interface CompactionsInFlight {
    public operator fun invoke(): List<CompactionSlot>

    /** Head keys whose commands stop whole at a restart (`hands_over == false`). */
    public fun stopWholeHeads(): Set<String> = emptySet()

    /** Holds new compactions on [heads] (every head when null) for [forMs] before the wait reads
     *  (Head.compactionHold); null once held. */
    public fun hold(forMs: Long, heads: Collection<String>? = null): String? = null
}

/** Where a restart the daemon took on stands. */
public sealed class RestartPhase {
    /** No restart was asked for. */
    public data object Idle : RestartPhase()

    /** Taken on, and waiting for [compactions] to finish before the drain. */
    public data class Waiting(val compactions: List<CompactionSlot>) : RestartPhase()

    /** The drain was requested: the daemon is stopping, and its supervisor brings it back. */
    public data object Draining : RestartPhase()
}

public class RestartAfterCompactions(
    compactions: CompactionsInFlight,
    private val scope: CoroutineScope,
    private val log: LogSink,
    pollMs: Long = INFLIGHT_POLL_MS,
) {
    private val wait = CompactionWait(
        output = TerminalOutput { line -> log("[control] restart: ${LogSafe.str(line.removePrefix(CLI_PREFIX))}\n") },
        inflight = object : UpgradeInflight {
            override fun invoke(): InflightRead = InflightRead.Count(0, compactions(), compactions.stopWholeHeads())

            override fun hold(forMs: Long, heads: Collection<String>?): String? = compactions.hold(forMs, heads)
        },
        pollMs = pollMs,
    )
    private val lock = Any()
    private var pending: Job? = null
    private var pendingMode: CompactionWaitMode = CompactionWaitMode.ALL_REQUESTED
    private var drained = false

    /** Takes a restart on. [RestartPhase.Draining] means the CALLER requests the drain, once its own
     *  answer is written (DaemonRoutes' order: a daemon tearing itself down must not race its reply
     *  out of the socket it closes). [RestartPhase.Waiting] means [shutdown] runs here, after the wait.
     *  A second request while one waits changes nothing, unless it is [now]: that ends the wait.
     *  When [handsOver] is true and [waitAll] is false, only compactions on heads that stop whole are waited for. */
    public fun request(
        now: Boolean,
        shutdown: ShutdownDaemon,
        waitAll: Boolean = false,
        handsOver: Boolean = false,
    ): RestartPhase {
        val (phase, started) = synchronized(lock) {
            val waiting = pending
            if (waiting != null && !now) return RestartPhase.Waiting(wait.waiting(pendingMode))
            waiting?.cancel()
            pending = null
            val mode =
                if (handsOver && !waitAll) CompactionWaitMode.STOPS_WHOLE_ONLY else CompactionWaitMode.ALL_REQUESTED
            val compactions = if (now) emptyList() else wait.waiting(mode)
            if (compactions.isEmpty()) {
                drained = true
                return RestartPhase.Draining
            }
            pendingMode = mode
            pending = scope.launch(start = CoroutineStart.LAZY) { drainAfterWait(shutdown, mode) }
            RestartPhase.Waiting(compactions) to pending
        }
        // Started once it is recorded: a wait that ends at once has to find itself pending to drain.
        started?.start()
        return phase
    }

    public fun phase(): RestartPhase = synchronized(lock) {
        when {
            pending != null -> RestartPhase.Waiting(wait.waiting(pendingMode))
            drained -> RestartPhase.Draining
            else -> RestartPhase.Idle
        }
    }

    // A cancelled wait (a `now` that drained already) ends in the interrupt and never drains again;
    // the check under the lock covers a `now` that lands between the wait's end and this drain.
    private suspend fun drainAfterWait(shutdown: ShutdownDaemon, mode: CompactionWaitMode) {
        val waited = Cancellables.runCatchingCancellable { runInterruptible { wait.await(mode) } }
        val mine = currentCoroutineContext().job
        waited.exceptionOrNull()?.let { failure ->
            synchronized(lock) { if (pending === mine) pending = null }
            log(
                "[control] restart: the wait for compactions failed " +
                    "(${LogSafe.str(SafeFailureText.render(failure))}); restart again, or with now=1\n",
            )
            return
        }
        val still = synchronized(lock) {
            (pending === mine).also { current ->
                if (current) {
                    pending = null
                    drained = true
                }
            }
        }
        if (still) shutdown()
    }
}

private const val CLI_PREFIX = "splice: "
