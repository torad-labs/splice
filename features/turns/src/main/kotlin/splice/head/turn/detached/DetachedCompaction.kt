// NEW: detached compaction ownership from handoff through recording, replay, and permit settlement.
package splice.head.turn.detached

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.head.compact.CompactionReplay
import splice.head.compact.HeldReply
import splice.head.turn.SealedDrive
import splice.head.turn.TurnDrive
import splice.head.turn.TurnInputs
import splice.head.wire.FrameRecording
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

// why: inspect bounded coroutine-recovery cause wrappers without following a cyclic Throwable chain forever.
private const val CANCELLATION_CAUSE_DEPTH = 4

/** What a collected turn holds for its re-send: the terminal's one reply, its status included. A named seam
 *  rather than a lambda (HD-22, like [splice.head.wire.UsagePayloadBuilder]): any
 *  `(TurnDrive) -> HeldReply?` satisfied it under a name the call site can document. */
internal fun interface HeldCollectAnswer {
    public suspend operator fun invoke(drive: TurnDrive): HeldReply?
}

internal class DetachedCompaction(
    private val providerKey: String,
    private val log: LogSink,
    private val sealedDrive: SealedDrive,
    private val replay: CompactionReplay,
    private val scope: CoroutineScope,
    private val context: CoroutineContext,
    private val turns: DetachedTurns,
) {
    /** Captured state is allocated before handoff; launch allocation failures still settle ownership. */
    @OptIn(DelicateCoroutinesApi::class)
    fun launch(drive: TurnDrive, inputs: TurnInputs, key: String, recording: FrameRecording): Job {
        var completed = false
        var kept = false
        var launched = false
        val claimed = AtomicBoolean(false)
        return Cancellables.withCleanup({
            if (!launched && claimed.compareAndSet(false, true)) abandonLaunch(inputs, key, recording)
        }) {
            replay.begin(key, recording)
            inputs.slot.markHandedOff()
            // ATOMIC enters the cleanup scopes even when head stop races the launch.
            val job = scope.launch(context, start = CoroutineStart.ATOMIC) {
                // Dispatch may enqueue then throw while starting a worker. Only the winning owner can drive.
                if (!claimed.compareAndSet(false, true)) return@launch
                try {
                    Cancellables.withCleanup({
                        if (drive.channel.detached.get()) log(finishLine(drive, recording, kept))
                    }) {
                        Cancellables.withCleanup({ inputs.slot.held.release() }) {
                            Cancellables.withCleanup({
                                kept = keepRecording(drive, completed)
                                replay.finish(key, recording, keep = kept)
                            }) {
                                driveRecorded(drive, recording) { completed = true }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    Cancellables.withCleanup({ reportFatalCleanup(cancelled) }) { throw cancelled }
                }
            }
            launched = true
            turns.track(job, drive)
            job
        }
    }

    private fun abandonLaunch(inputs: TurnInputs, key: String, recording: FrameRecording) {
        Cancellables.withCleanup({ inputs.slot.held.release() }) {
            Cancellables.withCleanup({ replay.finish(key, recording, keep = false) }) {
                recording.complete(whole = false)
            }
        }
    }

    /** Cancellation bypasses CoroutineExceptionHandler; fatal cleanup must still have a safe diagnostic. */
    private fun reportFatalCleanup(cancelled: CancellationException) {
        generateSequence<Throwable>(cancelled) { it.cause }.take(CANCELLATION_CAUSE_DEPTH).forEach { cause ->
            cause.suppressed.filterIsInstance<Error>().forEach { fatal ->
                log("[$providerKey] detached compaction fatal cleanup: ${SafeFailureText.render(fatal)}\n")
            }
        }
    }

    /** The non-stream sibling of [launch], for every collect turn with a session (a compaction or not): a collect turn
     *  has no frames to record, so the drive settles its COLLECTED reply into [hold] under [key]'s answer ledger. A
     *  cleanly ended drive whose client left keeps it for the re-send; a delivered or failed one is told only to the
     *  re-sends already waiting, a failure with its own status. The nesting mirrors [launch]: the slot and the
     *  hold settle whichever way the drive ends, an abandoned launch or a cancelled drive settles null, and a crash
     *  reports through the same safe handler. A drive whose client left also writes its perf row here, because the call
     *  that would have written it after the delivery is over. */
    @OptIn(DelicateCoroutinesApi::class)
    fun launchCollected(
        drive: TurnDrive,
        inputs: TurnInputs,
        key: String,
        hold: CompletableDeferred<HeldReply?>,
        held: HeldCollectAnswer,
    ): Job {
        var completed = false
        var kept = false
        var launched = false
        val claimed = AtomicBoolean(false)
        return Cancellables.withCleanup({
            if (!launched && claimed.compareAndSet(false, true)) {
                Cancellables.withCleanup({ inputs.slot.held.release() }) {
                    Cancellables.withCleanup({ replay.answers.finish(key, hold, null, keep = false) }) { }
                }
            }
        }) {
            inputs.slot.markHandedOff()
            var answer: HeldReply? = null
            val job = scope.launch(context, start = CoroutineStart.ATOMIC) {
                if (!claimed.compareAndSet(false, true)) return@launch
                try {
                    Cancellables.withCleanup({
                        if (drive.channel.detached.get()) log(finishLineCollected(drive, kept))
                    }) {
                        Cancellables.withCleanup({ inputs.slot.held.release() }) {
                            Cancellables.withCleanup({
                                kept = keepRecording(drive, completed)
                                replay.answers.finish(key, hold, answer, keep = kept)
                                if (drive.channel.detached.get()) drive.collectPerf.publish(drive)
                            }) {
                                Cancellables.withCleanup({ drive.channel.flushQuietly() }) {
                                    Cancellables.withCleanup({ completed = true }) {
                                        // A head-owned cut writes a collected reply too. Give followers the same
                                        // error, not a missing answer that suggests a retry after a tool effect.
                                        sealedDrive.driveSealingCancellation(drive, seal = false)
                                        answer = held(drive)
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    Cancellables.withCleanup({ reportFatalCleanup(cancelled) }) { throw cancelled }
                }
            }
            launched = true
            turns.track(job, drive)
            job
        }
    }

    private fun finishLineCollected(drive: TurnDrive, kept: Boolean): String {
        val who = drive.sessionTag()?.let { "session $it" } ?: "no session"
        val what = if (drive.meta.compact) "compaction" else "non-stream turn"
        return if (kept) {
            "[$providerKey] detached $what finished ($who): " +
                "its collected answer held for a byte-identical retry\n"
        } else {
            "[$providerKey] detached $what ended without a clean answer ($who): " +
                "nothing held; a waiting retry is told how it ended, a later one runs upstream\n"
        }
    }

    private fun keepRecording(drive: TurnDrive, completed: Boolean): Boolean =
        completed && drive.channel.detached.get() && drive.emitter.endedCleanly

    private fun interface RecordingCompleted {
        operator fun invoke()
    }

    /** Record the terminal's verdict, then flush even when completion fails; neither replaces the drive failure. */
    private suspend fun driveRecorded(
        drive: TurnDrive,
        recording: FrameRecording,
        completed: RecordingCompleted,
    ) {
        Cancellables.withCleanup({ drive.channel.flushQuietly() }) {
            Cancellables.withCleanup({
                recording.complete(drive.emitter.endedCleanly)
                completed()
            }) {
                sealedDrive.driveSealingCancellation(drive)
            }
        }
    }

    private fun finishLine(drive: TurnDrive, recording: FrameRecording, kept: Boolean): String {
        val who = drive.sessionTag()?.let { "session $it" } ?: "no session"
        return if (kept) {
            "[$providerKey] detached compaction finished ($who): " +
                "${recording.size} frames held for a byte-identical retry\n"
        } else {
            "[$providerKey] detached compaction ended without a terminal frame ($who): " +
                "nothing held; a retry runs upstream\n"
        }
    }
}
