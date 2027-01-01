// NEW: desktop-antigravity (door chat). Streams or collects a directly-driven Anthropic Messages
// turn through the sole L3 wire terminals (SseEmitter / CollectingTerminal) so non-HTTP providers
// like Antigravity's `agy acp` speak exact Anthropic SSE/JSON without duplicating wire framing or
// terminal literals.
package splice.head.wire.direct

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import splice.core.failure.ClientWire
import splice.core.failure.CompactionFit
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.RequestFacts
import splice.core.failure.StoppedBy
import splice.core.failure.TurnVoice
import splice.core.model.ModelCatalog
import splice.core.model.ModelTierSuffix
import splice.core.model.UsageSizing
import splice.core.parse.AnthropicParse
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.MonoClock
import splice.core.wire.ErrorEnvelope
import splice.core.wire.SHOULD_RETRY_HEADER
import splice.head.ClientWindowWitness
import splice.head.GatewayTurn
import splice.head.GatewayTurns
import splice.head.compact.CompactClassifier
import splice.head.hold.ResendLedger
import splice.head.wire.CollectingTerminal
import splice.head.wire.NATIVE_CLIENT_PING_MS
import splice.head.wire.SseEmitterFactory
import splice.head.wire.TurnTerminal
import splice.head.wire.TurnWiring
import splice.head.wire.UsagePayloadBuilder
import splice.http.ClientConnectionClose
import splice.http.JsonReply
import splice.http.SseResponse
import java.io.IOException
import java.io.Writer

/** Serves an Anthropic streaming or collected Messages turn via [SseEmitter] / [CollectingTerminal]. */
public class DirectAnthropicTurn(
    private val catalog: ModelCatalog,
    private val voice: HeadVoice,
    clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    // A failure Claude Code answers by sending the turn again reaches a fresh agy session with the whole chat
    // replayed. One that comes back on that re-send ends the turn, as on a head (ResendLedger).
    private val resends = ResendLedger(clock)
    private val emitters = SseEmitterFactory()
    private val wiring = TurnWiring()
    private val clientWindow = ClientWindowWitness()

    /** [model]'s turn served on [surface]'s call, its counts scaled to its turn's windows: the one its session holds
     *  and the one its gateway read off the request. */
    internal suspend fun serve(surface: DirectToolSurface, model: String, stream: Boolean, drive: DirectTurnDrive) {
        val call = surface.call
        val usagePayload = wiring.usagePayloadBuilder(model, sizing(call, model, surface.turn))
        val replyModel = surface.turn.read.asked?.let(ModelTierSuffix::strip) ?: model
        val request = RequestFacts(compaction = false, firstExchange = false)
        val told = resends.voiceOf(voice, surface.sessionHint, surface.resendHash, request)
        if (stream) {
            serveStream(call, replyModel, usagePayload, told, drive)
        } else {
            serveCollected(call, replyModel, usagePayload, told, drive)
        }
    }

    /** True when [request] carries Claude Code's positive summarizer marker. */
    public fun isCompaction(request: JsonObject): Boolean =
        CompactClassifier().classifyCompact(AnthropicParse.fromRaw(request).typed).compact

    /** Reactive compaction is an HTTP admission response, even for a streaming request.
     *  A transport limit is not a new model window. Use the estimate only to size a summary retry.
     *  When [singleMessageOverflow] is true, the latest user message overflows on its own so history compaction
     *  cannot fit it; marking `firstExchange` emits the non-compacting refusal instead of destroying history. */
    public suspend fun promptOverflow(
        call: ApplicationCall,
        request: JsonObject,
        fit: CompactionFit,
        singleMessageOverflow: Boolean = false,
    ) {
        val body = AnthropicParse.fromRaw(request).typed
        val facts = RequestFacts(
            compaction = CompactClassifier().classifyCompact(body).compact,
            firstExchange = singleMessageOverflow || body.messages.none { it.role == "assistant" },
            compactionFit = fit,
        )
        val cause = FailureCause.Provider.TooLong(limitTokens = null, whileAnswering = false)
        val at = Position(Moment.ADMISSION, streamBegan = false)
        val answer = ClientWire.answer(cause, at)
        val line = voice.turn(facts).ending(cause, at, answer)
        val envelope = ErrorEnvelope.of(answer.type.wireName, line.text)
        call.response.header(SHOULD_RETRY_HEADER, false.toString())
        JsonReply(HttpStatusCode.fromValue(checkNotNull(answer.status)), JsonWire.string(envelope)).send(call)
    }

    /** A local count in the same input units as a Messages response. */
    public fun countInput(call: ApplicationCall, model: String, turn: GatewayTurn, estimate: Long): Long =
        sizing(call, model, turn).scale(estimate)

    private fun sizing(call: ApplicationCall, model: String, turn: GatewayTurn): UsageSizing =
        clientWindow.sizing(call, catalog, model, sessionId = null, turn = turn)

    private suspend fun serveStream(
        call: ApplicationCall,
        model: String,
        usagePayload: UsagePayloadBuilder,
        told: TurnVoice,
        drive: DirectTurnDrive,
    ) {
        val response = SseResponse { out ->
            // A quiet ACP prompt has no next write on which to discover a lost reader.
            whileConnected(call) {
                writeStream(out, model, usagePayload, GatewayTurns.clientPingMs(call), told, drive)
            }
        }
        call.respond(response)
    }

    internal suspend fun writeStream(
        out: Writer,
        model: String,
        usagePayload: UsagePayloadBuilder,
        pingMs: Long = NATIVE_CLIENT_PING_MS,
        told: TurnVoice = voice.anyTurn,
        drive: DirectTurnDrive,
    ) {
        val write = DirectClient(out, pingMs)
        val emitter = emitters.create(
            write = write,
            model = model,
            usagePayload = usagePayload,
            voice = told,
        )
        try {
            // Admission has completed. Start the message even if agy is still quietly waiting for quota.
            write.open()
            emitter.ensureStarted()
            val outcome = coroutineScope {
                val client = launch { write.keepAlive(emitter) }
                try {
                    drive(emitter)
                } finally {
                    client.cancelAndJoin()
                }
            }
            finish(emitter, outcome)
        } catch (cancelled: CancellationException) {
            emitter.abandon()
            throw cancelled
        } catch (failure: IOException) {
            HandledFailures.record("direct_anthropic_turn.write_stream", failure)
            emitter.abandon()
        } catch (failure: IllegalStateException) {
            HandledFailures.record("direct_anthropic_turn.write_stream", failure)
            emitter.abandon()
        }
    }

    private suspend fun serveCollected(
        call: ApplicationCall,
        model: String,
        usagePayload: UsagePayloadBuilder,
        told: TurnVoice,
        drive: DirectTurnDrive,
    ) {
        val terminal = CollectingTerminal(model, usagePayload, voice = told)
        // A collected turn writes nothing until it ends, so only the connection says its reader left.
        whileConnected(call) { finish(terminal, drive(terminal)) }
        val status = HttpStatusCode.fromValue(terminal.httpStatus())
        JsonReply(status, JsonWire.string(terminal.responseBody())).send(call)
    }

    /** Runs [answer], cancelling it when [call]'s client closes its connection. */
    private suspend inline fun whileConnected(call: ApplicationCall, crossinline answer: suspend () -> Unit) {
        coroutineScope {
            val disconnect = launch {
                ClientConnectionClose.await(call)
                this@coroutineScope.cancel("Desktop client disconnected")
            }
            try {
                answer()
            } finally {
                disconnect.cancel()
            }
        }
    }

    private suspend fun finish(terminal: TurnTerminal, outcome: DirectTurnOutcome) {
        val error = outcome.error
        if (error != null) {
            terminal.closeAll()
            // Desktop replays a bare stream error as two whole requests. Commit a final stop
            // to this stream with a signed notice, without inventing an answer.
            val superseded = (error as? FailureCause.Splice.Stopped)?.by == StoppedBy.SUMMARY_SUPERSEDED
            val exhausted = error is FailureCause.Provider.Limited && error.spent
            if (superseded || exhausted) terminal.noticeRefusal(error)
            terminal.emitError(error)
            return
        }
        terminal.ensureStarted()
        terminal.closeAll()
        terminal.emitTerminal(
            hasToolUse = outcome.hasToolUse,
            incomplete = outcome.incomplete,
            usage = outcome.usage,
        )
    }
}
