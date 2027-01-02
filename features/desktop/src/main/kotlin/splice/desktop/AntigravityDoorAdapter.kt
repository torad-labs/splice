// NEW: desktop-antigravity (door chat). Adapts [AntigravityDoorEngine] streaming events onto
// [DirectAnthropicTurn]'s sole L3-compliant wire sink for Claude Desktop Chat turns.
package splice.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.failure.LimitWindow
import splice.core.failure.LoginOwner
import splice.core.failure.ProviderWordsFilter
import splice.core.failure.RefusedBy
import splice.core.failure.ServerFault
import splice.core.failure.StoppedBy
import splice.core.index.WireBlockIndex
import splice.core.json.SpliceJson
import splice.core.model.ModelCatalog
import splice.core.turn.CacheWrite
import splice.core.turn.SpliceNotice
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.UsageMeasure
import splice.core.turn.UsageOrigin
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.weights.REQUESTED_MODEL_HEADER
import splice.core.wire.HttpStatus
import splice.head.GatewayTurn
import splice.head.wire.direct.DirectAnthropicTurn
import splice.head.wire.direct.DirectModes
import splice.head.wire.direct.DirectOffer
import splice.head.wire.direct.DirectTool
import splice.head.wire.direct.DirectToolSurface
import splice.head.wire.direct.DirectTurnOutcome
import splice.http.JsonReply
import splice.http.RefusalVoice
import splice.provider.antigravity.AGY_NO_MODEL_PREFIX
import splice.provider.antigravity.AGY_PROMPT_REFUSED_MSG
import splice.provider.antigravity.AGY_PROMPT_TOO_LONG_PREFIX
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.door.AntigravityDoorEngine
import splice.provider.antigravity.door.DoorAgySink
import splice.provider.antigravity.door.DoorAgyTurnResult
import splice.provider.antigravity.door.DoorOpeningHandoff
import splice.provider.antigravity.door.DoorToolAnswer
import splice.provider.antigravity.door.DoorToolHandler
import splice.upstream.sse.WireSink
import java.time.Instant

public class AntigravityDoorAdapter(
    catalog: ModelCatalog,
    private val engine: AntigravityDoorEngine,
    private val policies: ToolSurfacePolicyResolver? = null,
    private val modes: DirectModes? = null,
) {
    private val voice = RefusalVoice("splice: ")
    private val directTurn = DirectAnthropicTurn(catalog, HeadVoice(ANTIGRAVITY_KEY, loginCommand = "agy acp --login"))
    private val json = SpliceJson.ignoreUnknown
    private val handoff = DoorOpeningHandoff()

    private fun request(turn: GatewayTurn): JsonObject? =
        turn.read.request ?: JsonScalars.objectOrNull(json, turn.body.decodeToString())

    /** agy says nothing of the weights that answer, so a call that names its weights is refused before it is sent. */
    private suspend fun refusesPin(call: ApplicationCall): Boolean {
        if (REQUESTED_MODEL_HEADER !in call.request.headers) return false
        voice.refuse(call, HttpStatus.BAD_REQUEST, "Antigravity cannot show which weights would answer this request")
        return true
    }

    public suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        if (refusesPin(call)) return
        val body = request(turn)
            ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, "the request body is not a JSON object")
        val surface = DirectToolSurface(call, turn, body, policies)
        val upstreamModel = JsonScalars.str(body, "model").orEmpty()
        val offer = when (val prepared = surface.prepare(upstreamModel, modes)) {
            is DirectOffer.Refused -> return voice.refuse(call, HttpStatus.BAD_REQUEST, prepared.reason)
            is DirectOffer.Ready -> prepared
        }
        val stream = JsonScalars.str(body, "stream") == "true"
        // Ktor may start the SSE writer after respond() returns. Keep the reservation and
        // any temporary compaction session alive for the lifetime of the actual drive.
        val compact = directTurn.isCompaction(offer.request)
        engine.holdResponse {
            surface.serve(directTurn, upstreamModel, stream) { wire ->
                val sink = DoorWireSink(wire, offer.tools, stream)
                val outcome = engine.serve(
                    offer.request,
                    upstreamModel,
                    sink,
                    surface.sessionHint,
                    compact,
                    surface.auxiliary,
                    surface.desktopInput,
                )
                result(outcome)
            }
        }
    }

    private fun result(res: DoorAgyTurnResult): DirectTurnOutcome =
        when (res) {
            is DoorAgyTurnResult.Completed -> DirectTurnOutcome(
                hasToolUse = res.hasToolUse,
                incomplete = res.incomplete,
                usage = usage(res),
            )
            is DoorAgyTurnResult.Failed -> DirectTurnOutcome(
                error = if (res.summarySuperseded) {
                    FailureCause.Splice.Stopped(StoppedBy.SUMMARY_SUPERSEDED)
                } else {
                    classifyFailure(res)
                },
            )
        }

    private fun usage(res: DoorAgyTurnResult.Completed): Usage {
        val fields = buildMap {
            if (res.measuredInput) put(UsageField.INPUT, UsageMeasure.INPUT)
            if (res.measuredOutput) put(UsageField.OUTPUT, UsageMeasure.OUTPUT)
            if (res.cachedReadTokens != null) put(UsageField.CACHED, UsageMeasure.CACHE_READ)
            if (res.cachedWriteTokens != null) put(UsageField.CACHE_WRITE, UsageMeasure.CACHE_WRITE)
        }
        return Usage(
            inputTokens = res.inputTokens,
            outputTokens = res.outputTokens,
            cachedTokens = res.cachedReadTokens ?: 0,
            cacheWrite = CacheWrite(res.cachedWriteTokens ?: 0),
            reported = fields.keys,
            origin = UsageOrigin(measured = fields.values.toSet()),
        )
    }

    private fun limit(res: DoorAgyTurnResult.Failed): FailureCause.Provider.Limited {
        val reset = res.quotaReset ?: return FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.OTHER)
        val at = Instant.now().plusMillis(reset.inWholeMilliseconds)
        return FailureCause.Provider.Limited(
            Lift.At(at, firm = true, source = LiftSource.BODY),
            LimitWindow.OTHER,
            ProviderWordsFilter.of(res.message.substringAfterLast(". ")),
            spent = true,
        )
    }

    private fun classifyFailure(res: DoorAgyTurnResult.Failed): FailureCause.Provider = when {
        res.invalidRequest -> FailureCause.Provider.Rejected(false, ProviderWordsFilter.of(res.message))
        res.signedOut -> FailureCause.Provider.AuthRejected(LoginOwner.SPLICE)
        res.limited -> limit(res)
        res.message.startsWith(AGY_NO_MODEL_PREFIX) ->
            FailureCause.Provider.ModelMissing(res.message.removePrefix(AGY_NO_MODEL_PREFIX).trim())
        res.message == "A response attempt was blocked by content safety filters" ->
            FailureCause.Provider.Refused(RefusedBy.FILTER, ProviderWordsFilter.of(res.message))
        res.message == AGY_PROMPT_REFUSED_MSG ->
            FailureCause.Provider.Refused(RefusedBy.MODEL, ProviderWordsFilter.of(res.message))
        res.message.startsWith(AGY_PROMPT_TOO_LONG_PREFIX) ->
            FailureCause.Provider.TooLong(limitTokens = null, whileAnswering = false)
        else -> FailureCause.Provider.ServerError(
            ServerFault.BAD_GATEWAY,
            ProviderWordsFilter.of(res.message),
            recoverySpent = res.recoverySpent,
        )
    }

    public suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
        if (refusesPin(call)) return
        val body = request(turn)
        val active = body?.let(handoff::active)
        // Count the same history that will reach agy. Preserve the original wire estimate for an uncut request.
        val bytes = if (active == null || active === body) turn.body.size.toLong() else JsonWire.byteSize(active)
        val estimate = (bytes / CHARS_PER_TOKEN).coerceAtLeast(1L)
        val upstreamModel = JsonScalars.str(active, "model").orEmpty()
        val count = directTurn.countInput(call, upstreamModel, turn, estimate)
        val payload = buildJsonObject { put("input_tokens", count) }
        JsonReply(HttpStatusCode.OK, JsonWire.string(payload)).send(call)
    }

    private class DoorWireSink(
        private val wire: WireSink,
        tools: Map<String, DirectTool>,
        private val stream: Boolean,
    ) : DoorAgySink {
        override val localTools = tools.mapValues { (_, tool) ->
            DoorToolHandler { input ->
                val answer = tool.answer(input)
                DoorToolAnswer(answer.text, answer.error)
            }
        }
        private var thinkingBlock: WireBlockIndex? = null
        private var textBlock: WireBlockIndex? = null

        override val live: Boolean get() = stream

        override suspend fun onNotice(text: String) {
            if (!stream) return
            closeThinking()
            closeText()
            val idx = wire.openThinking()
            wire.thinkingDelta(idx, text)
            wire.signatureDelta(idx, SpliceNotice.SIGNATURE)
            wire.closeBlock(idx)
        }

        override suspend fun onThinking(text: String) {
            closeText()
            val idx = thinkingBlock ?: wire.openThinking().also { thinkingBlock = it }
            wire.thinkingDelta(idx, text)
        }

        override suspend fun onText(text: String) {
            closeThinking()
            val idx = textBlock ?: wire.openText().also { textBlock = it }
            wire.textDelta(idx, text)
        }

        override suspend fun onToolUse(id: String, name: String, inputJson: String) {
            closeThinking()
            closeText()
            val idx = wire.openTool(id, name)
            if (inputJson.isNotEmpty()) wire.inputJsonDelta(idx, inputJson)
            wire.closeBlock(idx)
        }

        private suspend fun closeThinking() {
            thinkingBlock?.let { wire.closeBlock(it) }
            thinkingBlock = null
        }

        private suspend fun closeText() {
            textBlock?.let { wire.closeBlock(it) }
            textBlock = null
        }
    }
}

// why: standard rough UTF-8 byte-to-token heuristic for local count_tokens estimates when agy has no tokenizer RPC.
private const val CHARS_PER_TOKEN = 4
