// PORT-OF: splice/gateway/head/HeadServer.kt (refusal, fallback and local activity answers before the
// drive) @ 1caedd6 — split from TurnPreparation.
package splice.head.turn

import splice.core.failure.Decline
import splice.core.failure.FailureCause
import splice.core.failure.StoppedBy
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.session.ActivityAction
import splice.core.wire.AnthropicRequest
import splice.head.ActivityLabel
import splice.head.ActivitySamples
import splice.head.HeadDeps
import splice.head.MessageEdges
import splice.head.RefusedRequest
import splice.upstream.Provider

/** The requests that are refused, answered locally or moved before the drive: model fallback,
 *  the pre-drive refusals, message-edge observation and the local activity label. */
internal class PreDriveGuards(
    /** The same dialect owns preparation and credential admission. */
    private val provider: Provider,
    private val deps: HeadDeps,
) {
    private val activityLabel = ActivityLabel()
    private val activitySamples = ActivitySamples(deps.seams.clock)
    private val messageEdges = MessageEdges(deps.seams.events)

    /** A session's own fallback model while the one it asks for is held on every login (Nov 13, 2026). */
    private val heldFallback = HeldModelFallback(deps.quotaBundle, provider.catalog, deps.log, deps.traffic.held)

    /** Applies the session's own fallback model when the one it asked for is held on every login. */
    fun fallback(received: AnthropicTurnBody, sessionId: String?, door: String?): AnthropicTurnBody =
        heldFallback.applied(received, sessionId, door)

    /** The requests refused before they are built: a model this head does not proxy, (V4-319) the one stream=false
     *  re-send of a turn the operator stopped, which LiveTurns tells by its session and messages, and whatever the
     *  provider's dialect cannot carry. The re-send is answered here and never built or sent upstream; the 400
     *  ends the client's turn with no further request (the probe on Claude Code 2.1.283). Each carries [asked], so
     *  its refusal is recorded (PreDriveRefusals.refusePrepared). */
    fun refusalOf(parsed: AnthropicTurnBody, asked: RefusedRequest): Preparation.Rejected? = when {
        !provider.catalog.contains(parsed.typed.model) -> {
            // The line names the model the head's roster lacks: an unmapped tier's own model, not the tier's alias.
            val unserved = provider.catalog.refusals.unserved(parsed.typed.model)
            Preparation.Rejected(FailureCause.Splice.Declined(Decline.UnknownModel(unserved)), asked)
        }
        !parsed.typed.stream && deps.traffic.liveTurns.refusesResend(asked.sessionId, parsed.raw) ->
            Preparation.Rejected(
                FailureCause.Splice.Stopped(StoppedBy.CONSOLE),
                asked.copy(detail = "re-send of a stopped turn refused (no upstream turn)"),
            )
        else -> provider.requestRefusal(parsed)?.let { refused ->
            Preparation.Rejected(refused.cause, refused.detail?.let { asked.copy(detail = it) } ?: asked)
        }
    }

    /** V4-130: the console's session facts for this parsed request. */
    fun observeMessages(parsed: AnthropicTurnBody, sessionId: String?) {
        messageEdges.observe(sessionId, parsed.typed)
        messageEdges.answered(sessionId, parsed.typed)
    }

    /** The locally answered activity label, or null when the turn goes on to the drive. */
    fun activity(parsed: AnthropicTurnBody, sessionId: String?, perf: TurnPerf): Preparation.Local? {
        val action = activityLabel.labelFor(parsed.typed)
        if (action == null) {
            nearMissLabelQuery(parsed.typed, sessionId)
            sampleActivity(parsed.typed, sessionId)
            return null
        }
        return local(action, parsed.typed, sessionId, perf)
    }

    /** V4-265: a working session's own turn is its activity sample, at the side query's pace; see
     *  ActivityLabel for why the client's query alone left a team's Activity empty. */
    private fun sampleActivity(request: AnthropicRequest, sessionId: String?) {
        if (sessionId == null) return
        val action = activityLabel.sampleOf(request) ?: return
        if (activitySamples.due(sessionId)) deps.seams.events.activityLabel(sessionId, action)
    }

    /** A reworded activity side query rides upstream as an ordinary turn; the console counts it. */
    private fun nearMissLabelQuery(request: AnthropicRequest, sessionId: String?) {
        if (activityLabel.looksLikeSideQuery(request)) deps.seams.events.labelQueryUpstream(sessionId)
    }

    // The activity side query never reaches a model: see ActivityLabel for the measurement.
    private fun local(
        action: ActivityAction,
        request: AnthropicRequest,
        sessionId: String?,
        perf: TurnPerf,
    ): Preparation.Local {
        perf.mark(PerfKeys.PARSE)
        val said = "activity label answered locally: \"${action.label}\" (${who(sessionId)}no upstream turn)"
        deps.log("[${provider.key}] $said\n")
        sessionId?.let(activitySamples::sampled)
        deps.seams.events.activityLabel(sessionId, action)
        return Preparation.Local(action.label, request.model, sessionId, request.stream)
    }

    private fun who(sessionId: String?): String = sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}, " } ?: ""
}
