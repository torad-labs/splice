// PORT-OF: splice/gateway/head/HeadServer.kt (prepareTurn, Preparation/Ready/Rejected) @ 1caedd6 —
// invariants unchanged: parse → validate → classify → build as ONE named phase, with a single scan
// of system + last-user text shared by classification and shadow instrumentation, and the
// forwarded-header merge whose operand order (`prepared.extraHeaders + forwardedClientHeaders`)
// is what makes the CALLER's value replace the provider's configured default. Split out (HD-24);
// Preparation WIDENED private nested -> internal, because HeadAdmission dispatches on it.
//
// TWO MORE OUTCOMES (2026-09-05), both "this head answers without an upstream turn": Local — the
// activity side query Claude Code sends every 30 s (ActivityLabel), and Replay — a compaction retry
// whose bytes match a compaction that outlived its first client (CompactionReplay). Local also answers
// (2026-11-16, server mode F9) a turn the server listener hands on with its notice (SERVED_NOTICE_HEADER): an older
// laptop told what to upgrade to, in the conversation, with nothing sent upstream.
//
// V4-130: every parsed request is also where the console's session facts are observed, because this
// is the one place that holds the typed request and the session header together: SendMessage edges
// (MessageEdges), the locally answered activity label, and a near-miss label query sent upstream.
//
// V4-131: a session bound to a team slot gets the slot's text (SlotInstructions) appended after the
// head's own layers, in APPEND mode whatever the head's system_prompt_mode, resolved per turn so an
// edit applies on the next turn. The turn whose slot text changed is marked in its perf row
// (SLOT_PROMPT_CHANGED): it is the one cold-cache turn an edit costs.
//
// V4-165 (concentration, 2026-09-19): building the provider's turn (compaction tail, request hash,
// prompt layers) moved verbatim to ProviderTurnBuild.kt, which also owns the guard that gives back
// what a provider's turn holds (BuiltTurn.onEnd) when preparation fails before the drive. A replayed
// compaction is never driven, so its build's hold ends here.
//
// V4-319: the re-send Claude Code makes of a stream the operator stopped is refused here, before it is
// built, so the stopped work never runs again upstream (LiveTurns' header has the probe behind it).
//
// Wave 6: body decode and shaping live in RequestDecoder, the pre-drive refusals and local activity
// answer in PreDriveGuards, and provider turn building and held-answer replay in TurnBuilder;
// this class keeps the phase sequence and the Preparation outcome shapes.
package splice.head.turn

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CompletableDeferred
import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.RequestFeature
import splice.core.model.UsageSizing
import splice.core.perf.PerfKeys
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.perf.TurnPerf
import splice.core.weights.ModelPin
import splice.head.AnthropicBodyParse
import splice.head.HeadDeps
import splice.head.OtherAnswer
import splice.head.OtherHeads
import splice.head.RefusedRequest
import splice.head.RelayHeaders
import splice.head.RequestBodyReader
import splice.head.UpstreamHeaders
import splice.head.compact.CompactionReplay
import splice.head.compact.HeldReply
import splice.head.surface.SessionSurface
import splice.head.wire.ClientInbound
import splice.head.wire.FrameRecording
import splice.upstream.BuiltTurn
import splice.upstream.Provider

internal sealed class Preparation {
    /** [inbound] is the request as it arrived, kept ONLY for a head whose trace is on (V4-174):
     *  null on every other head, so the body is not held twice for a turn nothing will read. The
     *  value is immutable; the trace reads it once when it begins.
     *  [messagesHash] is what a stop of this turn marks (V4-319, [MessagesHash]): a streaming turn's
     *  with a session, null otherwise, since only that turn's re-send can be told apart. */
    data class Ready(
        val built: BuiltTurn,
        val reply: ReplyShape,
        val inbound: ClientInbound?,
        val messagesHash: String?,
        /** The installed client can only compact after at least one assistant exchange exists. */
        val hasPriorExchange: Boolean,
        /** Whether a session sent this turn itself. A turn Claude Code sends for a subagent is served like any other
         *  and has no say in the model the command's logins are named for (AskedModels, Nov 12, 2026). */
        val own: Boolean = true,
        /** What the harness's capabilities read of the request (docs/specs/harness.md, decision 2). */
        val harness: HarnessAsked? = null,
        /** What of the request this turn runs without, because splice does not know it ([Provider.leftOut]). */
        val leftOut: List<String> = emptyList(),
        /** Retry identity on both transports, independent of the streaming stop mark. */
        val resendHash: String? = null,
    ) : Preparation() {
        val stream: Boolean get() = reply.stream
    }

    data class ReplyShape(
        val stream: Boolean,
        val usage: UsageSizing = UsageSizing(),
        val surface: SessionSurface? = null,
    )

    /** Refused while it was prepared: [cause] decides the answer (ClientWire at admission) and the line the client
     *  reads (the head's voice, failure-handling slice 2); [request] is what the refusal's log line, perf row and
     *  trace record of it (PreDriveRefusals.refusePrepared). Recorded since 2026-11-09, when a dialect refused every
     *  claudex turn for 67 minutes and the log, the perf file and the trace held nothing of it. */
    data class Rejected(val cause: FailureCause.Splice, val request: RefusedRequest = RefusedRequest()) : Preparation()

    /** Answered by the proxy itself, with no upstream turn: the activity side query (ActivityLabel), or, with
     *  [activity] false, the notice a team server sent in place of the turn (an out-of-date laptop's, server mode). */
    data class Local(
        val text: String,
        val model: String,
        val sessionId: String?,
        val stream: Boolean,
        val activity: Boolean = true,
    ) : Preparation()

    /** A byte-identical retry of a compaction whose first client gave up: served from its recording.
     *  [model] is the row id the retry asked for, for the honest error frame a follower is sealed
     *  with when the recording ends without a clean terminal. */
    data class Replay(
        val recording: FrameRecording,
        val key: String,
        val sessionId: String?,
        val model: String,
    ) : Preparation()

    /** The non-stream sibling of [Replay]: a collect retry follows the held reply of the non-stream turn (a
     *  compaction or not) that outlived its first client (HeldCollectAnswers) instead of starting it again —
     *  finished holds complete at once, still-driving ones settle when their detached drive ends. [compaction]: what
     *  the held turn was, which the line of a re-send whose turn never finished names. */
    data class Collected(
        val hold: CompletableDeferred<HeldReply?>,
        val key: String,
        val sessionId: String?,
        val model: String,
        val compaction: Boolean,
    ) : Preparation()

    /** Claude Code's stream:false fallback for a STREAMED compaction that lost its client: the same upstream
     *  bytes, so the same compaction. It follows that drive's [recording] and answers it collected into one
     *  body (RecordedAnswer) instead of starting a second read beside it (found 2026-10-25). */
    data class CollectedRecording(
        val recording: FrameRecording,
        val key: String,
        val sessionId: String?,
        val model: String,
    ) : Preparation()

    /** door-default, decision 9: a request that names another head's model, answered by that head ([answer]) and not
     *  built here. This head sends nothing upstream for it and writes no row of it: the row is the other head's. */
    data class Relayed(val answer: OtherAnswer) : Preparation()
}

internal class TurnPreparation(
    /** The same dialect owns preparation and credential admission. */
    internal val provider: Provider,
    private val deps: HeadDeps,
    bodyReader: RequestBodyReader,
    bodyParse: AnthropicBodyParse,
    /** What of the call rides upstream: a head's own caller headers (ClientAuth), or a gateway's, which carry none of
     *  the call's own credential (GatewayUpstreamHeaders). */
    upstream: UpstreamHeaders,
    replay: CompactionReplay = CompactionReplay(),
    others: OtherHeads? = null,
) {
    private val decoder = RequestDecoder(deps, bodyReader, bodyParse, others)
    private val guards = PreDriveGuards(provider, deps)
    private val builder = TurnBuilder(provider, deps, upstream, replay)

    /** [Materialized.TooLarge] rather than a [Preparation] case: the 413 belongs to the admission
     *  gate, which refuses the same request the same way for its declared Content-Length. */
    suspend fun prepareTurn(call: ApplicationCall, perf: TurnPerf): Materialized<Preparation> =
        when (val decoded = decoder.decode(call, perf)) {
            is DecodedRequest.TooLarge -> Materialized.TooLarge(decoded.limit)
            is DecodedRequest.Refused -> Materialized.Done(decoded.preparation)
            is DecodedRequest.Relayed -> Materialized.Done(Preparation.Relayed(decoded.answer))
            is DecodedRequest.Ready -> {
                val refused = pinRefusal(call)?.let { Preparation.Rejected(it, decoded.asked) }
                Materialized.Done(refused ?: preparedParsed(call, perf, decoded))
            }
        }

    private fun preparedParsed(
        call: ApplicationCall,
        perf: TurnPerf,
        decoded: DecodedRequest.Ready,
    ): Preparation {
        val shape = decoded.shape
        val named = decoded.asked
        val received = shape.body
        // A turn the server listener hands on to be answered with its notice alone (server mode, F9: a laptop older
        // than the server's minimum is told what to upgrade to), in the conversation, whatever model it asked.
        val notice = RelayHeaders.notice(call)
        if (notice != null) {
            perf.mark(PerfKeys.PARSE)
            deps.log("[${provider.key}] server notice answered locally (${who(named.sessionId)}no upstream turn)\n")
            return Preparation.Local(
                notice,
                received.typed.model,
                named.sessionId,
                received.typed.stream,
                activity = false,
            )
        }
        // Before anything reads the model: a refusal past here names the model the turn would have gone upstream as.
        // A turn that names its weights never goes on under another model, and is never answered by splice itself.
        val pinned = RelayHeaders.pin(call) != ModelPin.None
        val parsed = if (pinned) received else guards.fallback(received, named.sessionId, RelayHeaders.of(call).door)
        val asked = named.copy(model = parsed.typed.model)
        val sessionId = asked.sessionId
        guards.refusalOf(parsed, asked)?.let { return it }
        val admission = builder.admit(parsed)
        val leftOut = provider.leftOut(parsed)
        val refused = admission.refusal?.cause ?: unknownRefusal(leftOut)
        if (refused != null) return Preparation.Rejected(refused, asked)
        guards.observeMessages(parsed, sessionId)
        if (!pinned) guards.activity(parsed, sessionId, perf)?.let { return it }
        val arrival = TurnArrival(sessionId, asked.inbound, shape.surface, leftOut)
        return builder.build(call, parsed, arrival, perf, admission.build)
    }

    /** Why a turn that names its weights is refused before it is sent: a name that is no digest, servers that do not say
     *  which weights answer, or a notice that splice would answer with itself. */
    private fun pinRefusal(call: ApplicationCall): FailureCause.Splice.Declined? {
        val provable = provider.stampsModel && RelayHeaders.notice(call) == null
        val what = when (RelayHeaders.pin(call)) {
            ModelPin.None -> null
            ModelPin.Malformed -> RequestFeature.WEIGHTS_DIGEST
            is ModelPin.Pinned -> RequestFeature.NAMED_WEIGHTS.takeUnless { provable }
        }
        return what?.let { FailureCause.Splice.Declined(Decline.Untranslatable(it)) }
    }

    /** Why a turn that would run without [leftOut] is refused instead: only when the person turned that off. */
    private fun unknownRefusal(leftOut: List<String>): FailureCause.Splice.Declined? {
        if (leftOut.isEmpty()) return null
        val off = deps.policy.unknownFieldsOff() ?: return null
        return FailureCause.Splice.Declined(Decline.UnknownFields(leftOut, off.table))
    }

    private fun who(sessionId: String?): String = sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}, " } ?: ""
}
