// NEW: desktop-antigravity (door chat). Adapts [AntigravityDoorEngine] streaming events onto
// [DirectAnthropicTurn]'s sole L3-compliant wire sink for Claude Desktop Chat turns.
package splice.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.failure.CompactionFit
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.LoginOwner
import splice.core.failure.ProviderWordsFilter
import splice.core.failure.RefusedBy
import splice.core.failure.ServerFault
import splice.core.index.WireBlockIndex
import splice.core.json.SpliceJson
import splice.core.model.ModelCatalog
import splice.core.turn.CacheWrite
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.turn.Usage
import splice.core.turn.UsageField
import splice.core.turn.UsageMeasure
import splice.core.turn.UsageOrigin
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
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
import splice.provider.antigravity.door.DoorAgyDispatch
import splice.provider.antigravity.door.DoorAgySink
import splice.provider.antigravity.door.DoorAgyTurnResult
import splice.provider.antigravity.door.DoorToolAnswer
import splice.provider.antigravity.door.DoorToolHandler
import splice.provider.antigravity.door.DoorTurnScope
import splice.upstream.sse.WireSink

public class AntigravityDoorAdapter(
    catalog: ModelCatalog,
    private val engine: AntigravityDoorEngine,
    private val policies: ToolSurfacePolicyResolver? = null,
    private val modes: DirectModes? = null,
) {
    private val voice = RefusalVoice("splice: ")
    private val directTurn = DirectAnthropicTurn(catalog, HeadVoice(ANTIGRAVITY_KEY, loginCommand = "agy acp --login"))
    private val json = SpliceJson.ignoreUnknown

    public suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        val body = JsonScalars.objectOrNull(json, turn.body.decodeToString())
            ?: return voice.refuse(call, HttpStatus.BAD_REQUEST, "the request body is not a JSON object")
        val surface = DirectToolSurface(call, turn, body, policies)
        val upstreamModel = JsonScalars.str(body, "model").orEmpty()
        val offer = when (val prepared = surface.prepare(upstreamModel, modes)) {
            is DirectOffer.Refused -> return voice.refuse(call, HttpStatus.BAD_REQUEST, prepared.reason)
            is DirectOffer.Ready -> prepared
        }
        val stream = JsonScalars.str(body, "stream") == "true"
        val scope = DoorTurnScope(
            surface.sessionHint,
            offer.tools.keys,
            directTurn.isCompaction(offer.request),
            surface.auxiliary,
        )
        engine.withTurn(offer.request, upstreamModel, scope) { plan ->
            when (plan) {
                is DoorAgyDispatch.Overflow -> {
                    // Only the input is byte-capped. agy's answer does not share that envelope.
                    val input = (plan.bytes + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
                    val fit = CompactionFit(input, plan.limit / CHARS_PER_TOKEN, summaryTokens = 0)
                    directTurn.promptOverflow(call, offer.request, fit, singleMessageOverflow = plan.singleMessage)
                }
                is DoorAgyDispatch.Ready -> surface.serve(directTurn, upstreamModel, stream) { wire ->
                    result(plan.run(DoorWireSink(wire, offer.tools)))
                }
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
                error = classifyFailure(res),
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

    private fun classifyFailure(res: DoorAgyTurnResult.Failed): FailureCause.Provider = when {
        res.signedOut -> FailureCause.Provider.AuthRejected(LoginOwner.SPLICE)
        res.message.startsWith(AGY_NO_MODEL_PREFIX) ->
            FailureCause.Provider.ModelMissing(res.message.removePrefix(AGY_NO_MODEL_PREFIX).trim())
        res.message == "A response attempt was blocked by content safety filters" ->
            FailureCause.Provider.Refused(RefusedBy.FILTER, ProviderWordsFilter.of(res.message))
        res.message == AGY_PROMPT_REFUSED_MSG ->
            FailureCause.Provider.Refused(RefusedBy.MODEL, ProviderWordsFilter.of(res.message))
        res.message.startsWith(AGY_PROMPT_TOO_LONG_PREFIX) ->
            FailureCause.Provider.TooLong(limitTokens = null, whileAnswering = false)
        else -> FailureCause.Provider.ServerError(ServerFault.BAD_GATEWAY, ProviderWordsFilter.of(res.message))
    }

    public suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) {
        val estimate = (turn.body.size / CHARS_PER_TOKEN).coerceAtLeast(1)
        val upstreamModel = JsonScalars.objectOrNull(json, turn.body.decodeToString())
            ?.let { JsonScalars.str(it, "model") }.orEmpty()
        val count = directTurn.countInput(call, upstreamModel, turn, estimate.toLong())
        val payload = buildJsonObject { put("input_tokens", count) }
        JsonReply(HttpStatusCode.OK, JsonWire.string(payload)).send(call)
    }

    private class DoorWireSink(private val wire: WireSink, tools: Map<String, DirectTool>) : DoorAgySink {
        override val localTools = tools.mapValues { (_, tool) ->
            DoorToolHandler { input ->
                val answer = tool.answer(input)
                DoorToolAnswer(answer.text, answer.error)
            }
        }
        private var thinkingBlock: WireBlockIndex? = null
        private var textBlock: WireBlockIndex? = null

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
