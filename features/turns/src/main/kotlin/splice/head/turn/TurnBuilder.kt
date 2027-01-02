// PORT-OF: splice/gateway/head/HeadServer.kt (provider turn build, relay headers and held answers)
// @ 1caedd6 — split from TurnPreparation.
package splice.head.turn

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import splice.core.client.AGENT_HEADER
import splice.core.parse.AnthropicTurnBody
import splice.core.perf.PerfKeys
import splice.core.perf.PromptTokenEstimate
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.perf.TurnPerf
import splice.core.weights.REQUESTED_MODEL_HEADER
import splice.head.ClientWindowWitness
import splice.head.GatewayIntent
import splice.head.GatewayTurns
import splice.head.HeadDeps
import splice.head.RelayHeaders
import splice.head.UpstreamHeaders
import splice.head.compact.CompactClassifier
import splice.head.compact.CompactionReplay
import splice.head.port.HarnessRequests
import splice.head.port.HarnessShape
import splice.head.surface.SessionSurface
import splice.head.turn.review.AUTO_MODE_REVIEW
import splice.head.wire.ClientInbound
import splice.upstream.BuiltTurn
import splice.upstream.Provider

/** The request arrived with, beyond its parsed body: the client's session, the request itself
 *  when the head's trace will want it (V4-174), and what of it the turn runs without ([leftOut]) — one value, so
 *  the build path's signatures did not grow a parameter each. */
internal data class TurnArrival(
    val sessionId: String?,
    val inbound: ClientInbound?,
    val surface: SessionSurface?,
    val leftOut: List<String>,
)

/** A parent header alone identifies no child thread. Keep the provider session for routing
 * and policy, but never borrow the parent's tools, continuation or detached drive. */
private class ThreadAdmission(intent: GatewayIntent?, agent: String?, workedFor: String?) {
    val ownsThread = intent == null || intent.main || (intent.conversation && agent != null)
    val votesForModel = intent?.main ?: (agent == null && workedFor == null)
}

/** Builds the provider's turn from a parsed request, applies its routing and hidden-round state,
 *  and answers byte-identical retries from the held/recorded answer when one matches. */
internal class TurnBuilder(
    /** The same dialect owns preparation and credential admission. */
    private val provider: Provider,
    private val deps: HeadDeps,
    /** What of the call rides upstream: a head's own caller headers (ClientAuth), or a gateway's, which carry none of
     *  the call's own credential (GatewayUpstreamHeaders). */
    private val upstream: UpstreamHeaders,
    private val replay: CompactionReplay,
) {
    private val compactClassifier = CompactClassifier()
    private val clientWindow = ClientWindowWitness(deps.stores.clientWindows)
    private val providerTurns = ProviderTurnBuild(provider, deps, replay)

    /** Fix 4 of the Oct 27 Responses fixes: which earlier request of the same Claude Code turn each request
     *  continues, so the turn state its backend returned rides every request of that turn (ToolLoopTurns). */
    private val toolLoop = ToolLoopTurns()

    /** What a capability's rule reads of each request (docs/specs/harness.md, decision 2). */
    private val harnessRequests = HarnessRequests()

    fun admit(parsed: AnthropicTurnBody) = providerTurns.admit(parsed)

    fun build(
        call: ApplicationCall,
        received: AnthropicTurnBody,
        arrival: TurnArrival,
        perf: TurnPerf,
        construct: splice.upstream.AdmittedTurnBuilder,
    ): Preparation {
        // The subagent travels with the body, so a provider that keys a conversation can tell two subagents of one
        // session apart even when they open with identical words (code mode's turn key, Oct 27).
        val parsed = received.copy(agentId = call.request.headers[AGENT_HEADER]?.takeIf(String::isNotBlank))
        // One scan of system + last-user text: classification and shadow instrumentation share it.
        val compactProbe = compactClassifier.classifyCompact(parsed.typed)
        deps.stores.shadow.record(parsed.typed, compactProbe)
        perf.mark(PerfKeys.PARSE)
        val client = call.request.headers[HttpHeaders.UserAgent]
        val intent = GatewayTurns.of(call)?.read?.intent
        val turn = providerTurns.Turn(parsed, compactProbe.compact, arrival.sessionId, perf, client, intent)
        val fromProvider = turn.initial(construct)
        val rebuild = turn.takeUnless { provider.sendsMessages }
        return providerTurns.endingOnFailure(fromProvider) {
            val sized = if (compactProbe.compact) {
                val estimate = PromptTokenEstimate.forRequest(perf.count(PerfKeys.REQ_BYTES), parsed.typed)
                val meta = fromProvider.meta
                fromProvider.copy(meta = meta.copy(compaction = meta.compaction.copy(inputEstimateTokens = estimate)))
            } else {
                fromProvider
            }
            handedOn(call, parsed, arrival, perf, sized)
        }.let { prepared ->
            val harness = (prepared as? Preparation.Ready)?.harness ?: return@let prepared
            prepared.copy(harness = harness.copy(rebuild = rebuild))
        }
    }

    private fun handedOn(
        call: ApplicationCall,
        parsed: AnthropicTurnBody,
        arrival: TurnArrival,
        perf: TurnPerf,
        fromProvider: BuiltTurn,
    ): Preparation {
        val sessionId = arrival.sessionId
        // Every dialect's turn names its client session (2026-09-02): only the responses dialect
        // kept the id on its meta, so a chat or passthrough head's abort could not be tied to a
        // session. Stamped here, once, when the provider left it null, with the messages' hash a
        // session's row carries (V4-319's MessagesHash: without a session no re-send can be told apart).
        val messagesHash = sessionId?.let { MessagesHash.of(parsed.raw) }
        val scope = fromProvider.meta.scope.let {
            it.copy(sessionId = it.sessionId ?: sessionId, messagesHash = messagesHash)
        }
        val relay = RelayHeaders.of(call)
        val route = fromProvider.meta.route.copy(relay = relay)
        val prepared = fromProvider.copy(meta = fromProvider.meta.copy(scope = scope, route = route))
        val thread = ThreadAdmission(GatewayTurns.of(call)?.read?.intent, parsed.agentId, relay.workedFor)
        if (thread.ownsThread) toolLoop.join(prepared.meta, parsed, parsed.agentId)
        // The caller's headers that ride upstream ([UpstreamHeaders]). Per-turn headers already outrank the
        // provider's own in TurnDriver's merge, so a forwarded value REPLACES a configured default (e.g. the caller's
        // anthropic-version wins over the provider's), and UpstreamClient folds the casing.
        val named = relay.modelPin?.let { mapOf(REQUESTED_MODEL_HEADER to it) }.orEmpty()
        val forwarded = upstream.upstreamHeaders(call) + named
        val built = if (forwarded.isEmpty()) {
            prepared
        } else {
            prepared.copy(extraHeaders = prepared.extraHeaders + forwarded)
        }
        perf.mark(PerfKeys.BUILD)
        // A compaction retry whose bytes match a compaction that outlived its first client is answered from
        // what that drive left (TurnStreamer records it, LocalResponses serves it), on both transports: a
        // streaming retry replays the recording's frames; a collect retry follows a collect compaction's held
        // answer, or else collects a streamed one's recording, which is Claude Code's stream:false fallback
        // (found 2026-10-24 and 2026-10-25: a long session cold-prefilled on every interruption).
        // A non-stream turn of any kind is held the same way since 2026-11-09 (CollectTurn): a Claude Code subagent
        // re-sent one stream:false request 228 times in 25 hours, each re-send restarting its five minutes from zero.
        val usage = clientWindow.sizing(call, provider.catalog, route.originalModel, scope.sessionId)
        val reply = Preparation.ReplyShape(parsed.typed.stream, usage, arrival.surface)
        val replayed = heldFor(built, reply)
        val answered = parsed.typed.messages.any { it.role == "assistant" }
        // V4-165: a replayed turn is never driven, so what its build holds ends here, not at a drive.
        replayed?.let { built.onEnd?.ended() }
        return replayed ?: Preparation.Ready(
            built,
            reply,
            arrival.inbound,
            // V4-319: what a stop of this turn marks. A collect is never listed, so only a stream carries it there.
            messagesHash.takeIf { parsed.typed.stream },
            hasPriorExchange = answered,
            // A gatherer's request has no say in the command's usual model either (decision 9).
            own = thread.votesForModel,
            harness = HarnessAsked(
                harnessRequests.of(
                    parsed,
                    sessionId.takeIf { thread.ownsThread },
                    call,
                    built.meta.route.upstreamModel,
                    HarnessShape(
                        streams = parsed.typed.stream,
                        tools = parsed.typed.tools.isNotEmpty(),
                        answered = answered,
                        review = perf.count(AUTO_MODE_REVIEW) > 0L,
                        slotHeld = built.onEnd != null,
                        workedFor = relay.workedFor,
                        door = relay.door,
                    ),
                ),
                ownsThread = thread.ownsThread,
            ),
            leftOut = arrival.leftOut,
            resendHash = MessagesHash.forResend(parsed.raw, messagesHash),
        )
    }

    /** A streamed compaction's recording, or a non-stream turn's held reply (a compaction's or not). */
    private fun heldFor(built: BuiltTurn, reply: Preparation.ReplyShape): Preparation? {
        if (reply.stream && !built.meta.compact) return null
        val digest = reply.surface?.active?.policyDigest
        val key = replay.key(built.meta, built.requestBody, reply.usage, digest) ?: return null
        return if (reply.stream) replayFor(built, key) else collectedFor(built, key)
    }

    private fun replayFor(built: BuiltTurn, key: String): Preparation.Replay? {
        val recording = replay.lookup(key) ?: return null
        val state = if (recording.isComplete) "finished" else "still running"
        deps.log(
            "[${provider.key}] compaction retry matches a detached compaction ($state, " +
                "${who(built.meta.scope.sessionId)}replaying its answer, no upstream turn)\n",
        )
        return Preparation.Replay(recording, key, built.meta.scope.sessionId, built.meta.route.originalModel)
    }

    /** The collect sibling of [replayFor]: what the answer ledger holds under the same retry key, and else
     *  the recording of a streamed compaction the same key names, which is what Claude Code's fallback retries. */
    private fun collectedFor(built: BuiltTurn, key: String): Preparation? {
        val session = built.meta.scope.sessionId
        val model = built.meta.route.originalModel
        val hold = replay.answers.find(key)
        val recording = if (hold == null) replay.lookup(key) else null
        return when {
            hold != null -> {
                val state = if (hold.isCompleted) "held" else "still driving"
                val what = if (built.meta.compact) "compaction" else "non-stream"
                deps.log(
                    "[${provider.key}] collect $what retry matches a detached one ($state, " +
                        "${who(session)}following its held answer, no upstream turn)\n",
                )
                Preparation.Collected(hold, key, session, model, built.meta.compact)
            }
            recording != null -> {
                val state = if (recording.isComplete) "finished" else "still running"
                deps.log(
                    "[${provider.key}] collect compaction retry matches a detached streaming compaction ($state, " +
                        "${who(session)}collecting its recording into one body, no upstream turn)\n",
                )
                Preparation.CollectedRecording(recording, key, session, model)
            }
            else -> null
        }
    }

    private fun who(sessionId: String?): String = sessionId?.let { "session ${it.take(SESSION_TAG_CHARS)}, " } ?: ""
}
