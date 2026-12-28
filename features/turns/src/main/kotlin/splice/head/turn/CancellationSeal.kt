// PORT-OF: splice/gateway/head/TurnDriver.kt (the CancellationException catch block inside
// driveSealingCancellation) @ 86f1411 — invariants unchanged: seal the terminal honestly before a
// cancellation rethrows — client-gone -> abandon (nothing on the wire); still-connected -> an
// honest error frame so Claude Code retries instead of seeing a truncated HTTP 200. Its own file
// (HD-24) precisely because it is the L3 seal contract that must have exactly one copy shared by
// stream and collect; the try/catch skeleton that rethrows stays in TurnDriver so the control flow
// that owns the turn stays where the turn is driven.
//
// The seal records only the known completed raw-post prefix, never an estimate for
// the interrupted post. That prefix lives on TurnDrive because the round accumulator dies with a
// cancelled code-mode subtree. Normal aggregate outcomes still own normal completion accounting.
package splice.head.turn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import splice.core.failure.FailureCause
import splice.core.failure.StoppedBy
import splice.core.perf.OutcomeTag
import splice.core.perf.OutcomeTags
import splice.core.turn.TurnOutcome
import splice.core.util.LogSink
import splice.head.HeadHealthCounters
import splice.upstream.Provider
import java.io.IOException

/** A head-owned cut, issued before the server closes client sockets so the seal can still write the ending. */
internal open class HeadRestart : CancellationException("splice restarted while this request was running") {
    class Deadline : HeadRestart()
}

internal class CancellationSeal(
    private val provider: Provider,
    private val log: LogSink,
    private val telemetry: TurnTelemetry,
    private val health: HeadHealthCounters,
    private val usageStamp: TurnUsageStamp,
) {
    /** Coroutine recovery may wrap the explicit head-owned cancellation. */
    fun isRestart(cause: Throwable): Boolean = restart(cause) != null

    private fun restart(cause: Throwable): HeadRestart? =
        generateSequence(cause) { it.cause }.take(CAUSE_DEPTH).filterIsInstance<HeadRestart>().firstOrNull()

    private fun retainCleanup(original: CancellationException, cleanup: Throwable) {
        if (cleanup !== original) original.addSuppressed(cleanup)
    }

    /** Stamp the raw rounds that returned before cancellation, then seal. The seal writes the perf row,
     *  so a stamp after it left that row at zero while the usage store held the rounds' output. Any
     *  cleanup error is retained on [original], while the caller still rethrows that exact cancellation. */
    suspend fun stampAndSeal(drive: TurnDrive, seal: Boolean, original: CancellationException) {
        try {
            usageStamp.stampKnown(drive)
        } catch (cleanup: CancellationException) {
            retainCleanup(original, cleanup)
        } catch (cleanup: IOException) {
            retainCleanup(original, cleanup)
        } catch (cleanup: IllegalStateException) {
            retainCleanup(original, cleanup)
        }
        try {
            seal(drive, seal, original)
        } catch (cleanup: CancellationException) {
            retainCleanup(original, cleanup)
        } catch (cleanup: IOException) {
            retainCleanup(original, cleanup)
        } catch (cleanup: IllegalStateException) {
            retainCleanup(original, cleanup)
        }
    }

    /** [seal] selects the stream's terminal write. Collect has no half-open 200 to rescue, so generic
     *  cancellation only records its ending. A known head restart cancels the child rather than the
     *  connected parent call: collect can buffer the retry error and still send its 529 response.
     *  [cause] preserves the owner of the cut, including the operator's permanent stop ([endingOf]). */
    suspend fun seal(drive: TurnDrive, seal: Boolean, cause: Throwable) {
        if (isRestart(cause)) {
            telemetry.recordHeldTimes(drive)
        }
        // Flat when (not nested if) so the still-connected try/catch stays shallow:
        // catch → if(seal) → if(clientGone) → try would trip NestedBlockDepth's depth-4 ceiling.
        when {
            !seal -> recordUnstreamed(drive, cause)
            drive.emitter.hasEnded -> Unit
            drive.channel.clientGone.get() && !isRestart(cause) -> {
                drive.emitter.abandon()
                recordClientAbort(drive)
            }
            // clientGone flips only on a FAILED write, but Ktor/Netty cancels on
            // channel-inactive with no write having failed — a user abort mid-lull reaches here
            // still "connected". Emit FIRST; if the error frame can't reach the wire the cancel
            // WAS a client disconnect the ping/write path hadn't flagged, so reclassify it as an
            // abandon, not an error:cancelled (review 2026-07-22 round 3).
            //
            // NonCancellable because seal() is called FROM a CancellationException catch, so the Job
            // is ALREADY cancelling: emitError — the only suspend call in this function — would
            // rethrow CancellationException at its first suspension point instead of writing the
            // frame. That is not an IOException, so the catch below would MISS it and the log, the
            // perf row, the health bump and the abandon() reclassification would all be skipped,
            // handing the client exactly the truncated 200 this file exists to prevent.
            // A delivered terminal is already sealed. A cancellation before its write can release
            // that claim, so this seal still owes the connected client its one honest error frame.
            else -> withContext(NonCancellable) { sealConnected(drive, endingOf(drive, cause)) }
        }
    }

    /** A client that left mid-turn: the turn line a finished abandonment writes (TurnFinish), then the row. This ending
     *  wrote the row alone, so daemon.log showed the turn's send and nothing after it: on Nov 8-9, 2026 one subagent's
     *  non-stream request came back 228 times, each cut by Claude Code at 360s, and not one attempt left a line. */
    private suspend fun recordClientAbort(drive: TurnDrive) {
        log(telemetry.turnLine(drive, TurnOutcome.ClientAbandoned()))
        telemetry.recordPerf(drive, OutcomeTag.CLIENT_ABORT.wire)
    }

    private suspend fun recordUnstreamed(drive: TurnDrive, cause: Throwable) {
        if (drive.channel.clientGone.get() && !isRestart(cause)) {
            recordClientAbort(drive)
        } else {
            val ending = endingOf(drive, cause)
            if (isRestart(cause) && !drive.channel.clientGone.get()) {
                withContext(NonCancellable) { drive.emitter.emitError(ending.cause) }
            }
            // The trace says the line this ending is told with, whether or not a frame carried it.
            telemetry.recordPerf(drive, ending.outcome, ending = ending.cause)
        }
    }

    /** What a still-connected cancelled turn tells its client ([cause], which its terminal's voice says), and how it
     *  is journalled and counted. [local] bumps the head's own error count: a cancel the head or its watchdog caused,
     *  never the operator's stop. */
    private data class Ending(
        val cause: FailureCause,
        val kind: String,
        val detail: String,
        val outcome: String,
        val local: Boolean,
    )

    private fun endingOf(drive: TurnDrive, cause: Throwable): Ending {
        val fired = drive.watchdog.fired
        val restart = restart(cause)
        return when {
            // The operator's stop is permanent and never advertises a retry.
            generateSequence(cause) { it.cause }.take(CAUSE_DEPTH).any { it is OperatorStop } -> Ending(
                cause = FailureCause.Splice.Stopped(StoppedBy.CONSOLE),
                kind = "stopped",
                detail = ": the operator stopped the turn",
                outcome = OutcomeTags.error("stopped"),
                local = false,
            )
            restart != null -> restarted(drive, restart)
            // The no-progress limit is its OWN ending, not a cancellation: nobody cancelled this turn, splice
            // gave up on it because the model sent nothing for the limit. Recorded apart so Requests can list the
            // turns splice gave up on, and so a quiet model does not read as an overloaded provider (console
            // BUILD row 46). The client keeps the overloaded error type, which is the retryable shape.
            fired is splice.upstream.retry.WatchdogFired.TotalCap -> Ending(
                cause = fired.cause,
                kind = "turn-cap",
                detail = if (fired.atWall) {
                    ": the session's time limit ended the turn"
                } else {
                    ": no upstream progress within the limit, so splice gave up on the turn"
                },
                outcome = OutcomeTag.TURN_CAP.wire,
                local = true,
            )
            fired != null -> cancelled(fired.cause)
            else -> cancelled(FailureCause.Splice.Internal())
        }
    }

    private fun restarted(drive: TurnDrive, restart: HeadRestart): Ending {
        val by = when {
            !drive.signals.agentTool.started -> StoppedBy.RESTART
            restart is HeadRestart.Deadline -> StoppedBy.TOOL_HANDOVER
            else -> StoppedBy.TOOL_STOP
        }
        return Ending(
            cause = FailureCause.Splice.Stopped(by),
            kind = "restarted",
            detail = ": the head ended this request before closing its engine ($by)",
            outcome = OutcomeTag.RESTARTED.wire,
            local = true,
        )
    }

    private fun cancelled(why: FailureCause): Ending = Ending(
        cause = why,
        kind = "cancelled",
        detail = ": turn cancelled before terminal",
        outcome = OutcomeTag.CANCELLED.wire,
        local = true,
    )

    private suspend fun sealConnected(drive: TurnDrive, ending: Ending) {
        try {
            drive.emitter.emitError(ending.cause)
            log(telemetry.errTurn(ending.kind, drive, ending.detail))
            telemetry.recordPerf(drive, ending.outcome)
            if (ending.local) health.local()
        } catch (io: IOException) {
            // emitError's error frame could not reach the wire — the cancel WAS a client
            // disconnect the ping/write path hadn't flagged. Reclassify as a benign
            // abandon (emitError already sealed on IOException; the set is idempotent),
            // NOT an error:cancelled — no health bump (review 2026-07-22 round 3).
            log("[${provider.key}] turn cancelled + error frame unwritable (${io.message}); client gone\n")
            drive.emitter.abandon()
            if (ending.outcome == OutcomeTag.RESTARTED.wire) {
                // No frame carried the restart's line, and the trace still says it.
                telemetry.recordPerf(drive, ending.outcome, ending = ending.cause)
            } else {
                telemetry.recordPerf(drive, OutcomeTag.CLIENT_ABORT.wire)
            }
        }
    }
}

/** How far down a cancellation's causes the seal looks for an [OperatorStop]: the throw itself, and the
 *  copies coroutine stack recovery wraps around it. */
private const val CAUSE_DEPTH = 4
