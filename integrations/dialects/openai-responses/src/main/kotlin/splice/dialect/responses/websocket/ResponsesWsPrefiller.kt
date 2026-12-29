package splice.dialect.responses.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import splice.core.client.LocalLaunchHeaders
import splice.core.perf.OutcomeTag
import splice.core.perf.PerfKeys
import splice.core.perf.TurnPerf
import splice.core.perf.WsAttemptTiming
import splice.core.turn.TurnMeta
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.dialect.responses.stream.ResponsesRoundEnd
import java.io.IOException

/** Owns the optional no-generation prefix round, separate from normal client-facing WS turns. */
internal class ResponsesWsPrefiller(
    private val transport: WsUpstream,
    private val session: ResponsesWsSession,
    private val identity: ResponsesWsIdentity,
    private val metadata: ResponsesWsRequestMetadata,
    private val wssUrl: String,
    /** The prefix rides the same socket as the round, so the peer's frame limit holds for it too. */
    private val frameLimit: WsFrameLimit,
    private val log: LogSink,
) {
    fun context(seed: PrefillSeed): PrefillContext? {
        if (session.hasChain(seed.chain)) return null
        val prefillRequest = ResponsesWsPrefill.request(seed.request) ?: return null
        return PrefillContext(seed.chain, seed.key, seed.request, prefillRequest, seed.headers, seed.meta, seed.perf)
    }

    suspend fun run(context: PrefillContext): Boolean {
        val timing = context.perf?.let { WsAttemptTiming(it, recordLegacy = false) }
        var ending = OutcomeTag.UPSTREAM_FAILED.wire
        try {
            return runObserved(context, timing).also { if (it) ending = OutcomeTag.OK.wire }
        } catch (cancelled: CancellationException) {
            ending = OutcomeTag.CANCELLED.wire
            throw cancelled
        } finally {
            timing?.finish(ending)
        }
    }

    private suspend fun runObserved(context: PrefillContext, timing: WsAttemptTiming?): Boolean {
        var pending: ResponsesWsIdentity.PendingCommit? = null
        val attemptEpoch = session.epochOf(context.chain)
        val clientMetadata = metadata.forTurn(
            context.request,
            context.headers,
            context.meta.upstreamHeaders.snapshot().filterKeys { !LocalLaunchHeaders.privateHeader(it) },
        )
        var accepted = false
        try {
            val round = prefillRound(context, clientMetadata, timing)
            pending = round.commit
            val result = answered(round, context)
            val finalResult = when {
                !result.clean -> result
                pending == null -> PrefillResult(false, null, "prefill_commit_missing")
                else -> {
                    session.completed(context.chain, checkNotNull(pending), checkNotNull(result.responseId))
                    accepted = true
                    result
                }
            }
            if (finalResult.clean) {
                log("[ws] ${who(context.key, context.meta)} prefill complete code=clean_no_output\n")
            } else {
                bypass(context, finalResult.reason)
            }
            return finalResult.clean
        } finally {
            if (!accepted) session.clearedIfCurrent(context.chain, pending?.epoch ?: attemptEpoch)
        }
    }

    private suspend fun answered(round: PrefillRound, context: PrefillContext): PrefillResult = when {
        round.oversized -> PrefillResult(false, null, "prefill_frame_too_large")
        round.flow == null -> PrefillResult(false, null, "transport_unavailable")
        else -> {
            context.perf?.add(PerfKeys.WS_PREFILL_ROUNDS, 1)
            consume(round.flow, context.meta)
        }
    }

    /** The key's digest and the client session, the form every socket line names. */
    private fun who(key: String, meta: TurnMeta): String =
        "${identity.logKey(key)} session=${meta.scope.sessionId ?: "-"}"

    private fun bypass(context: PrefillContext, reason: String): Boolean {
        context.perf?.add(PerfKeys.WS_PREFILL_BYPASSES, 1)
        log("[ws] ${who(context.key, context.meta)} prefill bypass code=$reason; the round goes to HTTP\n")
        return false
    }

    private suspend fun prefillRound(
        context: PrefillContext,
        clientMetadata: JsonObject?,
        timing: WsAttemptTiming?,
    ): PrefillRound {
        var commit: ResponsesWsIdentity.PendingCommit? = null
        var oversized = false
        val flow = transport.round(
            key = context.key,
            handshake = WsHandshake(wssUrl, context.headers),
            isTerminal = { event -> JsonScalars.str(event["type"]) in ResponsesRoundEnd.ALL },
            session = context.meta.scope.sessionId,
        ) { connection ->
            connection.pulse.bindTiming(timing)
            val built = session.frameAndEpoch(
                context.chain,
                context.prefillRequest,
                connection.generation,
                clientMetadata,
            )
            oversized = frameLimit.over(connection.label, built.frame.json)
            if (oversized) {
                null
            } else {
                commit = ResponsesWsIdentity.PendingCommit(
                    context.prefillRequest,
                    connection.generation,
                    built.epoch,
                )
                log("[ws] ${who(context.key, context.meta)} prefill send code=reusable_instruction_tool_prefix\n")
                built.frame.json
            }
        }
        return PrefillRound(flow, commit, oversized)
    }

    private suspend fun consume(flow: Flow<JsonObject>, meta: TurnMeta): PrefillResult {
        var responseId: String? = null
        var emittedOutput = false
        return try {
            val completed = withTimeoutOrNull(PREFILL_TERMINAL_TIMEOUT_MS) {
                flow.collect { event ->
                    metadata.captureEvent(meta, event)
                    emittedOutput = emittedOutput || ResponsesWsPrefill.isOutputEvent(event)
                    responseId = ResponsesWsPrefill.responseIdIfCleanTerminal(event) ?: responseId
                }
                true
            } ?: false
            result(completed, emittedOutput, responseId, false)
        } catch (failure: IOException) {
            HandledFailures.record("ws.prefill_transport", failure)
            log("[ws] prefill transport failed type=IOException\n")
            result(false, emittedOutput, null, true)
        }
    }

    private fun result(
        completed: Boolean,
        emittedOutput: Boolean,
        responseId: String?,
        transportError: Boolean,
    ): PrefillResult = when {
        transportError -> PrefillResult(false, null, "prefill_transport_error")
        !completed -> PrefillResult(false, null, "prefill_terminal_timeout")
        emittedOutput -> PrefillResult(false, null, "unexpected_prefill_output")
        responseId == null -> PrefillResult(false, null, "prefill_not_cleanly_completed")
        else -> PrefillResult(true, responseId, "clean_no_output")
    }

    data class PrefillContext(
        val chain: String,
        val key: String,
        val request: JsonObject,
        val prefillRequest: JsonObject,
        val headers: Map<String, String>,
        val meta: TurnMeta,
        val perf: TurnPerf?,
    )

    data class PrefillSeed(
        val request: JsonObject,
        val chain: String,
        val key: String,
        val headers: Map<String, String>,
        val meta: TurnMeta,
        val perf: TurnPerf?,
    )

    private data class PrefillResult(val clean: Boolean, val responseId: String?, val reason: String)

    private data class PrefillRound(
        val flow: Flow<JsonObject>?,
        val commit: ResponsesWsIdentity.PendingCommit?,
        /** The prefix was over the peer's frame limit, so nothing was sent. */
        val oversized: Boolean,
    )
}

// why: keep a silent upstream from holding the user's turn indefinitely during internal setup.
private const val PREFILL_TERMINAL_TIMEOUT_MS = 30_000L
