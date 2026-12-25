// NEW: the two response shapes the proxy serves WITHOUT an upstream turn (2026-09-05): the activity
// label (ActivityLabel — composed here) and a detached compaction's recorded answer (CompactionReplay
// — replayed here). Both hold the admission slot for their own duration only, ride the same quota
// headers and usage payload a driven turn does, and write through SseResponse exactly as TurnStreamer does,
// so Claude Code cannot tell them from a model's answer — which is the point.
package splice.head.admission

import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.RequestFacts
import splice.core.model.UsageSizing
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.perf.TurnPerf
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.head.ClientWindowWitness
import splice.head.HeadDeps
import splice.head.compact.CompactionReplay
import splice.head.compact.RecordedAnswer
import splice.head.hold.HandOverHeaders
import splice.head.turn.Preparation
import splice.head.wire.CollectingTerminal
import splice.head.wire.FrameWrite
import splice.head.wire.OK_STATUS
import splice.head.wire.SseEmitterFactory
import splice.head.wire.TurnTerminal
import splice.head.wire.TurnWiring
import splice.head.wire.observation.LocalFrameDelivery
import splice.head.wire.observation.LocalResponseDelivery
import splice.http.SseResponse
import splice.upstream.Provider

internal class LocalResponses(
    private val provider: Provider,
    private val deps: HeadDeps,
    private val replay: CompactionReplay,
    /** The head's voice (failure-handling slice 2). A local answer is about no request of its own, and a compaction
     *  retry's ending is about the compaction it followed. */
    private val voice: HeadVoice,
) {
    private val emitters = SseEmitterFactory()
    private val wiring = TurnWiring()
    private val clientWindow = ClientWindowWitness(deps.stores.clientWindows)
    private val compactionVoice = voice.turn(RequestFacts(compaction = true, firstExchange = false))

    /** One text block, an end_turn terminal, zero usage: the side query is not a context read. */
    suspend fun answer(call: ApplicationCall, local: Preparation.Local, perf: TurnPerf) {
        RequestObservation.local(perf, local.model, local.sessionId, local.stream)
        val sizing = clientWindow.sizing(call, provider.catalog, local.model, local.sessionId)
        val usage = wiring.usagePayloadBuilder(local.model, sizing)
        quotaHeaders(call, local.sessionId)
        if (local.stream) {
            val stream = SseResponse { out ->
                val emitter = emitters.create(
                    write = LocalFrameDelivery(out, perf.observations, deps.seams.clock),
                    model = local.model,
                    usagePayload = usage,
                    voice = voice.anyTurn,
                )
                emitText(emitter, local.text)
            }
            call.respond(stream)
        } else {
            val terminal = CollectingTerminal(local.model, usage, voice = voice.anyTurn)
            emitText(terminal, local.text)
            call.respond(LocalResponseDelivery.terminal(terminal, perf))
        }
    }

    /** Every recorded frame, then every one still arriving while the compaction is in flight, kept alive
     *  through its silences ([RecordingFollower]). A
     *  client that hangs up on the replay too leaves the recording in place for the next retry;
     *  a delivered replay consumes it. A recording that ends WITHOUT a clean terminal (the drive
     *  was cancelled: its own client long gone, the seal abandons and writes nothing) is ended
     *  here with the honest error frame the seal gives an attached client, so this client retries
     *  as well — and finds the entry gone (CompactionReplay.finish), so that attempt runs upstream. */
    suspend fun replay(call: ApplicationCall, replayed: Preparation.Replay, perf: TurnPerf) {
        RequestObservation.local(perf, replayed.model, replayed.sessionId, true)
        quotaHeaders(call, replayed.sessionId)
        var frames = 0
        var whole = false
        val stream = SseResponse { out ->
            val write = LocalFrameDelivery(out, perf.observations, deps.seams.clock)
            val follower = RecordingFollower(write, deps.seams.ticker)
            whole = follower.follow(replayed.recording)
            frames = follower.frames
            if (!whole) sealFollower(replayed, write)
        }
        call.respond(stream)
        replay.consumed(replayed.key, replayed.recording)
        val who = replayed.sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}" } ?: "no session"
        deps.log(
            if (whole) {
                "[${provider.key}] compaction answer replayed ($who, $frames frames; the retry cost no upstream turn)\n"
            } else {
                "[${provider.key}] compaction retry followed a compaction that did not finish ($who, $frames frames; " +
                    "sealed with an error, the next retry runs upstream)\n"
            },
        )
    }

    /** The non-stream sibling of [replay]: wait out the held reply exactly as a stream follower waits
     *  on its recording's frames, then serve the ONE body this shape reads, with the status the turn's own
     *  client would have read. A delivered answer consumes the hold. A turn that failed answers with its own
     *  failure, and one that never reached its terminal (cancelled) with the honest error the follower is
     *  sealed with; either way the next attempt runs upstream (HeldCollectAnswers already dropped it). */
    suspend fun replayCollected(call: ApplicationCall, collected: Preparation.Collected, perf: TurnPerf) {
        RequestObservation.local(perf, collected.model, collected.sessionId, false)
        val who = collected.sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}" } ?: "no session"
        val what = if (collected.compaction) "compaction" else "non-stream turn"
        val reply = collected.hold.await()
        if (reply == null) {
            quotaHeaders(call, collected.sessionId)
            respondUnfinished(call, collected.model, collected.compaction)
            deps.log(
                "[${provider.key}] collect retry followed a $what that did not finish ($who; " +
                    "sealed with an error, the next retry runs upstream)\n",
            )
            return
        }
        // A limit handed to the client names its reset in the headers Claude Code sleeps on, as CollectTurn's own
        // answer does; clean answers carry the quota windows, and failures carry only their own headers.
        val handedOver = reply.answered?.let { HandOverHeaders.all(it, deps.traffic.upstream.retryWall()) }.orEmpty()
        if (reply.answered == null) quotaHeaders(call, collected.sessionId)
        handedOver.forEach { (name, value) -> call.response.header(name, value) }
        call.respond(LocalResponseDelivery.body(reply.body, perf, reply.status))
        val served = if (reply.status == OK_STATUS) "answer" else "failure (HTTP ${reply.status})"
        deps.log(
            "[${provider.key}] collect $what $served served from its hold ($who; the retry cost no " +
                "upstream turn)\n",
        )
        replay.answers.consumed(collected.key, collected.hold)
    }

    /** Claude Code's stream:false fallback for a streamed compaction that lost its client: follow that drive's
     *  recording to its end exactly as a streamed retry does, then answer the ONE body this shape reads,
     *  collected from the frames. A delivered body spends the recording as a streamed replay does; a drive that
     *  ended without its terminal answers the honest error, and the next attempt runs upstream. */
    suspend fun collectRecording(call: ApplicationCall, recorded: Preparation.CollectedRecording, perf: TurnPerf) {
        RequestObservation.local(perf, recorded.model, recorded.sessionId, false)
        quotaHeaders(call, recorded.sessionId)
        val who = recorded.sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}" } ?: "no session"
        val answer = RecordedAnswer()
        val whole = recorded.recording.follow { frame -> answer.accept(frame) }
        val body = answer.message()?.takeIf { whole }
        if (body == null) {
            respondUnfinished(call, recorded.model)
            deps.log(
                "[${provider.key}] collect compaction retry followed a streamed compaction that did not finish " +
                    "($who; sealed with an error, the next retry runs upstream)\n",
            )
            return
        }
        call.respond(LocalResponseDelivery.body(body, perf))
        replay.consumed(recorded.key, recorded.recording)
        deps.log(
            "[${provider.key}] collect compaction answer collected from its streamed recording ($who, " +
                "${recorded.recording.size} frames; the retry cost no upstream turn)\n",
        )
    }

    // The honest overload error a collect follower answers when the compaction it followed did not finish,
    // which Claude Code retries: the collect shape of the frame sealFollower writes for a streamed one.
    private suspend fun respondUnfinished(
        call: ApplicationCall,
        model: String,
        compaction: Boolean = true,
    ) {
        val terminal = CollectingTerminal(
            model,
            wiring.usagePayloadBuilder(model, UsageSizing()),
            voice = if (compaction) compactionVoice else voice.anyTurn,
        )
        terminal.emitError(FailureCause.Splice.CompactionUnfinished)
        call.respond(LocalResponseDelivery.terminal(terminal, observations = RequestObservation.of(call)))
    }

    // The one failure ending the wire knows (SseEmitter.emitError, L3): an overloaded error, which
    // Claude Code retries — the same frame CancellationSeal writes for an attached client.
    private suspend fun sealFollower(replayed: Preparation.Replay, write: FrameWrite) {
        val emitter = emitters.create(
            write = write,
            model = replayed.model,
            usagePayload = wiring.usagePayloadBuilder(replayed.model, UsageSizing()),
            voice = compactionVoice,
        )
        emitter.emitError(FailureCause.Splice.CompactionUnfinished)
    }

    // The quota windows ride every response (TurnStreamer / CollectTurn do the same): on a pooled
    // head the SESSION's selected account, not the primary's, or the bars would flip on every locally
    // answered side query (review 2026-09-14).
    private fun quotaHeaders(call: ApplicationCall, sessionId: String?) {
        deps.turnQuota.forSession(sessionId, null)
            ?.clientHeaders()
            ?.forEach { (name, value) -> call.response.header(name, value) }
    }

    private suspend fun emitText(terminal: TurnTerminal, text: String) {
        terminal.ensureStarted()
        val block = terminal.openText()
        terminal.textDelta(block, text)
        terminal.closeAll()
        terminal.emitTerminal(
            hasToolUse = false,
            incomplete = false,
            usage = Usage(reported = UsageField.entries.toSet()),
        )
    }
}
