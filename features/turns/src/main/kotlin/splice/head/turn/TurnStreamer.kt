// NEW: the SSE writer open + per-turn channel/emitter assembly.
// Split from TurnDriver (concentration, 2026-08-19) so neither file is
// billed for the other's subsystems. Same-package.
//
// A COMPACTION OUTLIVES ITS CLIENT (2026-09-05): Claude Code aborts an auto-compaction at 600 s of
// wall clock and retries the same bytes minutes later, and every abort used to cancel a 600 s
// upstream read. A compact stream turn is therefore driven on a scope the call's cancellation
// cannot reach, with a recording channel: a lost client detaches the channel and the turn runs on;
// its recorded answer serves the retry (CompactionReplay, LocalResponses). The admission slot goes
// with the drive and comes back when the upstream turn ends. Ordinary turns are untouched.
//
// The detached scope OUTLIVES A HEAD RESTART: HeadServer stops and starts on the same driver, so a
// stop ends the compactions still driving (cancelChildren) and never the scope. A recording is
// therefore made for every compaction, and the launch is ATOMIC so its finally settles the slot and
// the recording even when a cancellation lands between the check and the start.
package splice.head.turn

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splice.core.model.ModelTierSuffix
import splice.core.perf.PerfKeys
import splice.core.weights.SERVED_MODEL_HEADER
import splice.core.wire.SHOULD_RETRY_HEADER
import splice.head.HeadDeps
import splice.head.compact.CompactionReplay
import splice.head.turn.detached.DetachedCompaction
import splice.head.turn.detached.DetachedTurns
import splice.head.turn.stream.PendingSse
import splice.head.wire.ContentReached
import splice.head.wire.FrameRecording
import splice.head.wire.SseEmitter
import splice.head.wire.SseEmitterFactory
import splice.head.wire.StreamWiring
import splice.head.wire.ToolInputNotices
import splice.head.wire.TurnWiring
import splice.http.ClientConnectionClose
import splice.http.SseResponse
import splice.upstream.LifecycleScope
import splice.upstream.Provider
import splice.upstream.codemode.ProcessDispatchers
import kotlin.coroutines.CoroutineContext

internal class TurnStreamer(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val driveFactory: TurnDriveFactory,
    private val sealedDrive: SealedDrive,
    private val replay: CompactionReplay,
    /** Where a detached compaction runs: a NAMED owner (LifecycleScope: a supervisor, so one failing
     *  compaction never cancels a sibling) with no parent, so the call's cancellation cannot reach
     *  it, on the background lane of the runtime seam (HD-19). Injectable for the same reason the
     *  auth providers' prefetch scope is: a test can drain it before teardown. */
    private val detachedScope: CoroutineScope = LifecycleScope(ProcessDispatchers().background()),
    /** What a detached compaction's uncaught crash is handed to; a test observes it here. */
    detachedHandler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, e ->
        deps.log("[${provider.key}] detached compaction crashed (${e::class.simpleName})\n")
    },
) {
    private val emitters = SseEmitterFactory()
    private val wiring = TurnWiring(replies = deps.stores.clientWindows.replies)
    private val driveDispatcher = ProcessDispatchers().io()

    // The drive handles every turn failure itself; anything that still escapes a detached
    // compaction is a bug, logged by class (safe-failure-render) rather than lost to stderr.
    private val detachedContext = CoroutineName("compaction-detached") + detachedHandler

    /** The one detachment owner both transport shapes launch their compactions onto: the stop order
     *  cancels every child together and a restart can detach again either way. Named widening,
     *  HD-24 style: TurnDriver passes these into CollectTurn's launcher. */
    internal val detachScope: CoroutineScope get() = detachedScope
    internal val detachContext: CoroutineContext get() = detachedContext

    /** #525: the turns running on [detachedScope], each with its drive ([retireDetached]). */
    internal val detachTurns: DetachedTurns = DetachedTurns()

    /** The emitter whose pinger frames go through the pending response's progress port and whose
     *  content-reached answer reads what this turn has actually written to the client. */
    private fun streamingEmitter(inputs: TurnInputs, pending: PendingSse): SseEmitter {
        val meta = inputs.built.meta
        val perf = inputs.perf
        return emitters.create(
            write = pending.modelWrite,
            streaming = StreamWiring(
                pending::progress,
                ContentReached { perf.count(PerfKeys.CONTENT_FRAMES_OUT) > 0 },
                perf.wire,
                retryWrite = pending::retryProgress,
                ending = pending::ending,
                observed = perf.observed,
                toolInput = ToolInputNotices(deps.seams.clock, deps.policy.progressLine) {
                    pending.channel.lastFrameOr(inputs.t0)
                },
                opening = inputs.slot.reply.opening,
            ),
            model = meta.route.relay.askedModel?.let(ModelTierSuffix::strip)
                ?: meta.route.originalModel,
            usagePayload = wiring.usagePayloadBuilder(
                meta.route.originalModel,
                inputs.slot.reply.usage,
                meta.scope.sessionId,
            ),
            voice = inputs.voice,
        )
    }

    /** Drive the turn while holding HTTP status, then attach the SSE writer or return HTTP 400.
     * A detached compaction takes its slot as soon as its drive starts; [TurnInputs.markHandedOff]
     * is the durable cancellation-path signal, and this return reports the same handoff. */
    suspend fun stream(call: ApplicationCall, inputs: TurnInputs): Boolean {
        val built = inputs.built
        detachTurns.supersede(inputs, provider.key, deps.log)
        val replayKey = if (built.meta.compact) {
            replay.key(built.meta, built.requestBody, inputs.slot.reply.usage, inputs.policyDigest)
        } else {
            null
        }
        // A compaction always records: the detached scope outlives a head restart, so there is
        // always a scope to detach onto (the launch below is ATOMIC, so its finally settles the slot
        // and the recording even if the scope is cancelled in between).
        val recording = if (replayKey != null) FrameRecording(deps.seams.requestMaterializationGate.heap) else null
        // The head's quota windows ride every response as the headers Claude Code reads into its
        // rate_limits (the 5h/7d bars): the client sees the head's real plan usage, proxy or not.
        return coroutineScope {
            // Headers remain uncommitted until a model frame, a non-size error, or the hold expires.
            // Structural message_start/ping are staged, not counted as sent.
            val pending = pending(inputs, recording)
            val channel = pending.channel
            val emitter = streamingEmitter(inputs, pending)
            val drive = driveFactory.assembleDrive(inputs, emitter, channel)
            // Ktor's SseResponse body previously ran blocking Writer calls on its IO bridge.
            // The drive now starts before respond, so use the process IO adapter instead of Netty.
            val running = async(driveDispatcher) {
                try {
                    runPending(drive, inputs, replayKey, recording, pending)
                } finally {
                    pending.finish()
                }
            }
            // Staged pings cannot detect a disconnect before Ktor opens the response.
            // Netty's closeFuture is the same pre-response signal collect() already uses.
            val turnJob = requireNotNull(coroutineContext[Job])
            val watch = launch {
                ClientConnectionClose.await(call)
                channel.connectionClosed(turnJob)
            }
            try {
                respondPending(call, pending, running, drive)
                running.await()
            } catch (cancelled: CancellationException) {
                if (recording == null) {
                    pending.abortClient()
                } else {
                    withContext(NonCancellable) { pending.detachForRecording() }
                }
                throw cancelled
            } finally {
                watch.cancel()
            }
        }
    }

    private fun pending(inputs: TurnInputs, recording: FrameRecording?): PendingSse = PendingSse(
        inputs.perf,
        deps.seams.clock,
        inputs.trace,
        recording,
        live = inputs.live,
        wall = deps.traffic.upstream.retryWall,
        pinned = inputs.built.meta.route.relay.modelPin != null,
    )

    /** The quota windows the client reads. The turn's login is fixed once the provider accepted a request on it
     *  (SseRoundPost), not here: a held turn commits its stream with its line, and a login that joins during the hold
     *  still takes it (failure-handling slice 5). */
    private fun applyQuotaHeaders(call: ApplicationCall, drive: TurnDrive) {
        drive.quota?.clientHeaders()?.forEach { (name, value) -> call.response.header(name, value) }
    }

    private suspend fun respondPending(
        call: ApplicationCall,
        pending: PendingSse,
        running: Deferred<Boolean>,
        drive: TurnDrive,
    ) {
        val choice = pending.decide()
        if (provider.stampsModel) call.response.header(SERVED_MODEL_HEADER, drive.served.header)
        when (choice) {
            PendingSse.Decision.Stream -> {
                applyQuotaHeaders(call, drive)
                call.respond(
                    SseResponse { out ->
                        pending.attach(out)
                        try {
                            running.await()
                        } finally {
                            pending.channel.flushQuietly()
                        }
                    },
                )
            }
            is PendingSse.Decision.Overflow -> {
                // The drive's END is waited for here and its outcome is not read: the answer is already chosen, and
                // an outcome that is a cancellation is how the operator's stop ends the drive. await() rethrew it
                // before any response existed, the throw left the route, and Ktor answered 500 with the
                // cancellation's own message as the body (a stop before the first frame, CI run 42871163142).
                // The stop's 400 and x-should-retry false go out first; stream() reads the outcome after them.
                running.join()
                choice.headers.forEach { (name, value) -> call.response.header(name, value) }
                choice.shouldRetry?.let { call.response.header(SHOULD_RETRY_HEADER, it.toString()) }
                call.respond(CollectedReply(choice.body, HttpStatusCode.fromValue(choice.status), drive.perf))
            }
        }
    }

    private suspend fun runPending(
        drive: TurnDrive,
        inputs: TurnInputs,
        replayKey: String?,
        recording: FrameRecording?,
        pending: PendingSse,
    ): Boolean = if (replayKey == null || recording == null) {
        try {
            sealedDrive.driveSealingCancellation(drive)
        } finally {
            drive.channel.flushQuietly()
        }
        false
    } else {
        driveDetachable(drive, inputs, replayKey, recording, pending)
        true
    }

    /** Runs the drive on [detachedScope] and waits for it. Ktor cancelling THIS call (the client hung
     *  up mid-lull, no write having failed) detaches the channel and returns; the drive runs on.
     *  The slot goes with the drive (TurnInputs.slotHandedOff): released when the upstream turn
     *  ends, whichever way, not when this call does. */
    internal suspend fun driveDetachable(
        drive: TurnDrive,
        inputs: TurnInputs,
        key: String,
        recording: FrameRecording,
        pending: PendingSse,
    ) {
        val launcher =
            DetachedCompaction(provider.key, deps.log, sealedDrive, replay, detachedScope, detachedContext, detachTurns)
        val job = launcher.launch(drive, inputs, key, recording)
        try {
            job.join()
        } catch (e: CancellationException) {
            // Before Ktor opens SseResponse there is no writer to attach. Unblock the detached
            // drive and transfer staged structural frames into its replay recording.
            if (job.isActive && withContext(NonCancellable) { pending.detachForRecording() }) {
                val who = drive.sessionTag()?.let { "session $it, " } ?: ""
                deps.log(
                    "[${provider.key}] client gone (${who}call cancelled); " +
                        "the turn continues detached; its answer is held for a retry\n",
                )
            }
            throw e
        }
    }

    /** Head stop: a detached compaction has no head to record for — end the ones still driving
     *  (each finally releases its slot and drops its recording). The scope itself survives, because
     *  HeadServer restarts on this same streamer and a restart must be able to detach again. */
    fun stopDetached() {
        detachedScope.coroutineContext.cancelChildren()
    }

    /** #525: a retiring head ends only the detached turns it will not finish, and says how many of them were
     *  answering ([DetachedTurns.retire]). */
    fun retireDetached(): Int = detachTurns.retire()
}
