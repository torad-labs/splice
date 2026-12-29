// NEW: the daemon's run and its ordered stop: the shutdown hook, the startup job beside the signal wait, the halt
// watchdog armed when the signal fires, and the stop, which closes the control server startup owns, waits for startup to
// finish, drains the file lane and releases the daemon lock last.
//
// #523: a second signal, the hand-over. The next daemon asks this one to retire; it stops taking requests, releases
// the lock so the next daemon boots, and keeps running until the answers it was in the middle of have ended. Then,
// or at a stop signal, the ordered stop above runs as it always has.
package splice.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.daemon.ContainerWorker
import splice.app.daemon.DaemonLock
import splice.core.util.HandledFailures
import splice.storage.io.AsyncFileIo
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class DaemonRun(
    private val process: DaemonProcess,
    private val boundary: DaemonBoundary = DaemonBoundary(),
    private val stopDeadlineMs: Long? = null,
    private val retiredFinishMs: Long? = null,
    private val container: ContainerWorker? = null,
) {

    /** Registers the JVM shutdown hook and serves until the signal: the whole process-level stop path, as one seam so a
     *  test JVM can drive the real hook and the real ordered stop with a daemon it holds in startup. */
    internal suspend fun serve(
        daemon: Daemon,
        lock: DaemonLock,
        shutdownSignal: CompletableDeferred<Unit>,
        retireSignal: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        val budgets = ResolvedBudgets(
            stopDeadlineMs = stopDeadlineMs ?: DaemonStopBudgets.stopDeadlineMs(daemon.serverDrainSeconds),
            retiredFinishMs = retiredFinishMs ?: DaemonStopBudgets.retiredFinishMs(daemon.serverDrainSeconds),
        )
        // `addShutdownHook` takes an unstarted Thread — the one place in this process where the JVM
        // API itself demands the type. It comes from the platform factory rather than an ad-hoc
        // `Thread(...)` so that thread creation has a single seam here as it does in every executor.
        // The hook never stops anything: it asks main to (the signal) and waits, on a plain latch and not in a
        // coroutine, until main's ordered stop has finished. Bounded by the same ladder as the stop itself.
        val stopped = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(
            Executors.defaultThreadFactory().newThread {
                shutdownSignal.complete(Unit)
                stopped.await(budgets.stopDeadlineMs + TEARDOWN_TAIL_GRACE_MS, TimeUnit.MILLISECONDS)
            },
        )
        serveUntilShutdown(daemon, lock, DaemonSignals(shutdownSignal, retireSignal), stopped, budgets)
    }

    private data class ResolvedBudgets(val stopDeadlineMs: Long, val retiredFinishMs: Long)

    /** Serves until the signal completes (a control plane that could not bind, or the shutdown hook), then runs the
     *  ordered stop here, in main's own context, and releases the hook waiting on [stopped].
     *
     *  Startup runs beside the wait, not in front of it: a stop signal that arrives while `start` is still going
     *  (the port is bound, a head is still coming up) ends the wait at once, so this `finally` always runs. The halt
     *  watchdog is armed here, when the signal fires, so it bounds a stop that began mid-startup as well. A startup
     *  that fails completes the signal exceptionally, which rethrows here as it did when start ran inline. */
    private suspend fun serveUntilShutdown(
        daemon: Daemon,
        lock: DaemonLock,
        signals: DaemonSignals,
        stopped: CountDownLatch,
        budgets: ResolvedBudgets,
    ) {
        val shutdownSignal = signals.shutdown
        // Its own scope and a real dispatch: a startup blocked in a call that cannot be cancelled must neither hold
        // main off the wait below nor keep this function from returning once the stop has run.
        val startup = LifecycleScope(ProcessDispatchers().background()).async {
            daemon.start()
            // A control plane that could not bind asks for shutdown before start returns (ControlPlane.start).
            if (!shutdownSignal.isCompleted) process.bootEnded()
        }
        startup.invokeOnCompletion { cause -> if (cause != null) shutdownSignal.completeExceptionally(cause) }
        try {
            if (signals.retireAsked()) handOver(daemon, lock, startup, shutdownSignal, budgets)
        } finally {
            try {
                withContext(NonCancellable) {
                    process.runBoundedTeardown(budgets.stopDeadlineMs + TEARDOWN_TAIL_GRACE_MS, hardHalt) {
                        startup.cancel()
                        shutdown(daemon, lock, startup, budgets.stopDeadlineMs)
                    }
                }
            } finally {
                stopped.countDown()
            }
        }
    }

    private val hardHalt = HaltJvm { exitCode ->
        // The log lane is independent of whatever wedged retirement or stop.
        AsyncFileIo.drain(HALT_DRAIN_MS)
        Runtime.getRuntime().halt(exitCode)
    }

    // The ordered stop, run once by main after the signal inside runBoundedTeardown. The watchdog is the guarantee
    // SIGTERM lacked: gating JVM exit purely on stop() returning let one wedged head / non-daemon Netty thread turn
    // SIGTERM into a no-op (the operator then reached for SIGKILL, and the racing restart it invited — BS-4).
    // withTimeoutOrNull caps the cooperative stop; halt is the floor for the uninterruptible case a cancel can't
    // reach. The halt floor sits ABOVE the cooperative cap by a grace window: a stop that times out cooperatively at
    // exactly STOP_DEADLINE_MS must still get its drain() + lock.close() tail before the watchdog fires
    // (orchestrator review 2026-07-24 — equal deadlines raced the tail).
    private suspend fun shutdown(daemon: Daemon, lock: DaemonLock, startup: Job, stopDeadlineMs: Long) {
        val cooperative = withTimeoutOrNull(stopDeadlineMs) { stopSaid(daemon) }
        // The lock is the last thing released: a startup still unwinding may yet touch what it acquired. The wait has
        // no bound of its own; the halt watchdog this runs under is the bound.
        startup.join()
        // A stop the deadline cut short left a head start holding the gate, and that start may have finished since:
        // with startup over and the fences set nothing more can open, so the second pass stops what it opened. A stop
        // that failed partway is finished by it too. One that finished is `stopped`, and needs no second pass.
        if (cooperative?.isSuccess != true) stopSaid(daemon)
        release(lock)
    }

    private suspend fun stopSaid(daemon: Daemon): Result<Unit> =
        boundary.runCatchingDaemonBoundary { daemon.stop() }
            .also { HandledFailures.recordResult(it, "daemon.stop") }

    /** #523: this daemon hands over to the next one and finishes what it was answering. Startup is waited for first:
     *  the request arrives over the control server, which startup opens last, so the wait is over or nearly so. The
     *  lock is released once the heads' books are written and the control server has stopped taking connections, and
     *  the next daemon, which has been waiting on it, boots from there. A stop signal ends the wait for the kept answers, and the
     *  ordered stop that follows cuts what is still running. */
    private suspend fun handOver(
        daemon: Daemon,
        lock: DaemonLock,
        startup: Deferred<Unit>,
        shutdownSignal: CompletableDeferred<Unit>,
        budgets: ResolvedBudgets,
    ) {
        var unrecorded: IOException? = null
        process.runBoundedTeardown(budgets.stopDeadlineMs + TEARDOWN_TAIL_GRACE_MS, hardHalt) {
            if (container == null) {
                startup.join()
                daemon.retire()
                release(lock)
            } else {
                startup.await()
                daemon.retire()
                daemon.adopted.requireDetached()
                try {
                    release(lock, container)
                } catch (failure: IOException) {
                    unrecorded = failure
                }
            }
        }
        // A failed receipt does not transfer ownership. Finish already-detached answers within the
        // configured stop drain while still holding the lock, then go through ordered stop.
        val finishMs = unrecorded?.let { TimeUnit.SECONDS.toMillis(daemon.serverDrainSeconds.toLong()) }
            ?: budgets.retiredFinishMs
        finishAnswers(daemon, shutdownSignal, finishMs, budgets.stopDeadlineMs)
        unrecorded?.let { throw it }
    }

    private suspend fun finishAnswers(
        daemon: Daemon,
        shutdownSignal: CompletableDeferred<Unit>,
        finishMs: Long,
        stopDeadlineMs: Long,
    ) {
        val finishCap = finishMs + stopDeadlineMs + TEARDOWN_TAIL_GRACE_MS
        process.runBoundedTeardown(finishCap, hardHalt) {
            coroutineScope {
                val finishing = launch {
                    HandledFailures.recordResult(
                        boundary.runCatchingDaemonBoundary { daemon.finish(finishMs) },
                        "daemon.finish",
                    )
                }
                select<Unit> {
                    shutdownSignal.onAwait { }
                    finishing.onJoin { }
                }
                finishing.cancel()
            }
        }
    }

    /** A live container transfer requires a successful flush and a receipt before the next worker gets the lock.
     *  Without a transfer, a flush failure is the last reportable signal before the halt watchdog. */
    private fun release(lock: DaemonLock, transfer: ContainerWorker? = null) {
        if (!AsyncFileIo.drain()) {
            check(transfer == null) { "container handover could not flush the file lane" }
            System.err.println("[daemon] file lane did not flush; telemetry writes may be lost\n")
        }
        transfer?.transferred()
        lock.close()
    }
}

/** The two things a serving daemon waits for: a stop, and (#523) the next daemon's request to hand over. */
internal class DaemonSignals(val shutdown: CompletableDeferred<Unit>, private val retire: CompletableDeferred<Unit>) {
    /** Waits for whichever comes first, and says whether it was the hand-over. A startup that failed completes
     *  [shutdown] exceptionally, which rethrows here as its await did. */
    suspend fun retireAsked(): Boolean = select {
        shutdown.onAwait { false }
        retire.onAwait { true }
    }
}

// How long a daemon that handed over waits for the answers it kept. A long answer on the largest models runs for
// several minutes, and one that is still running after this is cut with the restart line, as every running turn
// was before #523.
internal const val RETIRED_FINISH_MS = 15 * 60_000L

// Matches ServerListener's SERVER_STOP_TIMEOUT_MS so the cooperative cap leaves room for Netty teardown after drain.
private const val SERVER_CLOSE_MARGIN_MS = 5_000L

/** Scales the daemon's stop and handover budgets with `[server] drain_seconds` (#885), leaving the default ladder
 *  unchanged when `drain_seconds` is 0. */
internal object DaemonStopBudgets {
    fun stopDeadlineMs(drainSeconds: Int): Long {
        if (drainSeconds <= 0) return STOP_DEADLINE_MS
        return STOP_DEADLINE_MS + TimeUnit.SECONDS.toMillis(drainSeconds.toLong()) + SERVER_CLOSE_MARGIN_MS
    }

    fun retiredFinishMs(drainSeconds: Int): Long =
        maxOf(RETIRED_FINISH_MS, TimeUnit.SECONDS.toMillis(drainSeconds.coerceAtLeast(0).toLong()))
}
