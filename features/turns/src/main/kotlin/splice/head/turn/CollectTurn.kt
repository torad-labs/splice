// PORT-OF: splice/gateway/head/TurnDriver.kt (collect) @ 86f1411 — invariants unchanged: the
// non-stream sibling of TurnDriver.stream. This is the head-decoupling plan's pre-priced contingency
// (HD-24): the un-split TurnDriver.kt measured 1.83, just over the 1.8 gate, so collect's 18 lines
// move here exactly as pre-priced. [driver] is held (not a lambda — kt-no-lambda-seam) so [TurnDriver.driveSealingCancellation] stays the ONE copy of the
// L3 seal contract shared by stream and collect; the visibility widening (private -> internal) is
// named on that method.
package splice.head.turn

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import splice.core.model.ModelTierSuffix
import splice.core.util.JsonWire
import splice.core.util.WallClock
import splice.head.admission.TurnQuota
import splice.head.compact.HeldReply
import splice.head.hold.HandOverHeaders
import splice.head.turn.detached.DetachedCompaction
import splice.head.turn.detached.HeldCollectAnswer
import splice.head.wire.ClientAnswer
import splice.head.wire.ClientChannel
import splice.head.wire.CollectingTerminal
import splice.head.wire.DetachOwner
import splice.head.wire.ImmediateSseWriter
import splice.head.wire.TurnWiring
import splice.http.ClientConnectionClose
import splice.upstream.Provider
import java.util.concurrent.atomic.AtomicBoolean

internal class CollectTurn(
    private val provider: Provider,
    private val driveFactory: TurnDriveFactory,
    private val sealedDrive: SealedDrive,
    private val turnQuota: TurnQuota,
    /** One bundle for the four seams every detached collect needs; shared with the streaming path. */
    private val detachOwner: DetachOwner,
    /** The wall clock a handed-over limit's reset is told against: the head's retry wall. */
    private val wall: WallClock = WallClock(System::currentTimeMillis),
    private val wiring: TurnWiring = TurnWiring(),
) {
    /** Non-stream sibling of TurnDriver.stream: Claude Code sends stream:false on some internal
     *  calls (the Node predecessor served them by collecting the terminal object). Drives the SAME
     *  fold/translator/honesty machinery into a [CollectingTerminal], then writes ONE Anthropic
     *  Messages JSON body — no SSE channel, no liveness pinger. */
    suspend fun collect(call: ApplicationCall, inputs: TurnInputs): Boolean {
        val built = inputs.built
        val terminal = CollectingTerminal(
            built.meta.route.relay.askedModel?.let(ModelTierSuffix::strip)
                ?: built.meta.route.originalModel,
            wiring.usagePayloadBuilder(
                built.meta.route.originalModel,
                inputs.slot.reply.usage,
                built.meta.scope.sessionId,
            ),
            voice = inputs.voice,
            observed = inputs.perf.observed,
        )
        // Inert writer: collect never writes SSE frames. clientGone is flipped by Netty
        // closeFuture (HD-29), not by a failed write.
        val channel = ClientChannel(
            writer = ImmediateSseWriter(writeRaw = {}, flushRaw = {}),
            writeMutex = Mutex(),
            clientGone = AtomicBoolean(false),
            trace = inputs.trace,
            live = inputs.live,
        )
        // V4-174: no frames cross this channel, so the trace reads the collected answer instead —
        // at the turn record, once the terminal has closed and the body exists.
        // collect never commits a 200 before its terminal respondText — a cancelled collect is a
        // native connection abort client-side, and sealing there only wrote an error body nobody
        // reads while polluting localOriginErrors (review 2026-07-22 round 3).
        //
        // pingClient = false stays: there is no committed SSE channel to write a keepalive to
        // (THE FIX IS NOT A PINGER, HD-29). Ktor still does not cancel the call coroutine on this
        // path. Liveness is Netty closeFuture → [ClientChannel.connectionClosed] → parent cancel.
        // HeadEngine remains the bootstrap; this file is the second head file that names Netty,
        // and only to READ closeFuture off the call's ChannelHandlerContext.
        driveCollected(call, inputs, terminal, channel)
        // V4-99 item 3 held until the answer ledger existed: a collect turn WITH a hold hands its slot to
        // the detached drive exactly as the streaming compaction does (markHandedOff in the launcher); a
        // collect turn with no session ends with its call and returns no handoff.
        return false
    }

    /** The collect side's drive stage, extracted from [collect]: assembly with its 429 relay and the
     *  V4-174 collected-answer trace hook, liveness against the raw call, the attach-or-hold branch,
     *  the single body respond, and the deferred perf publish. */
    private suspend fun driveCollected(
        call: ApplicationCall,
        inputs: TurnInputs,
        terminal: CollectingTerminal,
        channel: ClientChannel,
    ) {
        val built = inputs.built
        detachOwner.turns.supersede(inputs, provider.key, detachOwner.log)
        inputs.trace?.collectedAnswer {
            ClientAnswer(
                terminal.httpStatus(),
                terminal.responseBody().let(JsonWire::string),
            )
        }
        // A non-stream turn records no frames: its hold is what a byte-identical retry follows
        // (Preparation.Collected → LocalResponses), so it detaches like a streaming compaction instead of
        // throwing its work away with the call. Every non-stream turn with a session is held since
        // 2026-11-09, not only a compaction: Claude Code hangs up a stream:false request at about 360 s and
        // sends it again, and on Nov 8-9 one subagent's request was sent 228 times in 25 hours, each send
        // restarting five minutes of upstream work. Bounds: the compaction hold's own (HeldCollectAnswers:
        // 32 holds, 2 hours, a settled hold evicted before a running one); a held drive keeps the one
        // inflight permit it was admitted with until its upstream turn ends, and a retry that follows it
        // takes none. A turn with no session cannot be tied to its re-send and runs attached as before.
        // reply-stream: no frames cross this channel either, so the live turn reads the same answer, once it is final.
        inputs.live?.answeredBy { terminal.responseBody() }
        val heldKey = detachOwner.replay.key(
            built.meta,
            built.requestBody,
            inputs.slot.reply.usage,
            inputs.policyDigest,
        )
        val drive = driveFactory.assembleDrive(inputs, terminal, channel, stream = false)
        drive.collectPerf.defer()
        coroutineScope {
            val parent = coroutineContext[Job]
            val watch = if (parent == null) {
                null
            } else {
                launch {
                    ClientConnectionClose.await(call)
                    // A held turn's reader is its hold from here on, so it is detached before the loss is visible:
                    // the drive never reads a client gone with no reader (ClientChannel.readerGone) and an upstream
                    // tear in between is carried on from, not taken for an abandoned turn.
                    if (heldKey != null) channel.detached.set(true)
                    channel.connectionClosed(parent)
                }
            }
            try {
                if (heldKey == null) {
                    sealedDrive.driveSealingCancellation(drive, pingClient = false, seal = false)
                } else {
                    runHeldCollect(drive, inputs, heldKey, terminal, channel)
                }
                respond(call, inputs, drive, terminal)
            } finally {
                watch?.cancel()
                withContext(NonCancellable) { drive.collectPerf.publish(drive) }
            }
        }
    }

    /** Runs [drive] under a detached collect whose reply outlives this call's client:
     *  join returns on clean completion; the call's cancellation detaches the channel first, so the
     *  drive finishes on its own scope and the hold answers the retry (DetachOwner.scope). */
    private suspend fun runHeldCollect(
        drive: TurnDrive,
        inputs: TurnInputs,
        key: String,
        terminal: CollectingTerminal,
        channel: ClientChannel,
    ) {
        val launcher = DetachedCompaction(
            provider.key,
            detachOwner.log,
            sealedDrive,
            detachOwner.replay,
            detachOwner.scope,
            detachOwner.context,
            detachOwner.turns,
        )
        // The reply the turn's own client would have read, a failure's status included: a re-send that waited on a
        // failed turn is told that failure, never a 200 carrying an error body.
        val job = launcher.launchCollected(
            drive,
            inputs,
            key,
            detachOwner.replay.answers.begin(key),
            HeldCollectAnswer { HeldReply(terminal.responseBody(), terminal.httpStatus(), terminal.answered) },
        )
        try {
            job.join()
        } catch (cancelled: CancellationException) {
            // The call's cancellation IS the lost client: flip both handoff atomics like
            // ClientChannel.detachIfRecording does for a recorded stream — [detached] is what
            // launchCollected's keep verdict reads, and these writes were inert anyway.
            withContext(NonCancellable) {
                // Detached first, so the drive never reads a client gone with no reader in between.
                channel.detached.set(true)
                channel.clientGone.set(true)
                val what = if (drive.meta.compact) "a compaction's" else "a non-stream turn's"
                detachOwner.log(
                    "[${provider.key}] $what client left mid-turn: it runs on detached, so a " +
                        "byte-identical retry can read its answer\n",
                )
            }
            throw cancelled
        }
    }

    private suspend fun respond(
        call: ApplicationCall,
        inputs: TurnInputs,
        drive: TurnDrive,
        terminal: CollectingTerminal,
    ) {
        // A limit handed to the client names its reset in the headers Claude Code sleeps on (slice 5). An answer the
        // provider gave carries the quota windows the client reads. Any other failure carries neither, as on the
        // streaming path: Claude Code reads the windows on a 429 as the limit it hit, and until Nov 17, 2026 a request
        // the provider refused with no window at all was shown as the spent week of the last login that was asked.
        val failure = terminal.answered
        val handedOver = failure?.let { HandOverHeaders.all(it, wall()) }.orEmpty()
        handedOver.forEach { (name, value) -> call.response.header(name, value) }
        if (failure == null) {
            turnQuota.forSession(inputs.built.meta.scope.sessionId, drive.account)
                ?.clientHeaders()?.forEach { (name, value) -> call.response.header(name, value) }
        }
        call.respond(
            CollectedReply(
                terminal.responseBody().let(JsonWire::string),
                HttpStatusCode.fromValue(terminal.httpStatus()),
                drive.perf,
            ),
        )
    }
}
