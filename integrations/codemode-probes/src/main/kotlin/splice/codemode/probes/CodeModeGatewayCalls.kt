package splice.codemode.probes

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.codemode.bridge.CODE_MODE_FIELD_INPUT
import splice.core.turn.GatewayCustomCall
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.noRequestUsage
import splice.core.util.JsonWire
import splice.upstream.RoundResult

internal object CodeModeGatewayCalls {
    fun exec(id: String, source: String): GatewayCustomCall = call(id, "exec", source)

    fun wait(id: String, cellId: String): GatewayCustomCall = call(
        id,
        "wait",
        JsonWire.string(
            buildJsonObject {
                put("cell_id", cellId); put("yield_time_ms", 1000)
            },
        ),
    )

    fun response(call: GatewayCustomCall?): TurnOutcome.Success = TurnOutcome.Success(
        false,
        false,
        noRequestUsage,
        handoffs = RoundHandoffs(customCalls = listOfNotNull(call)),
    )

    /** A stage's outcome in the probe report: the failure's own message, or the name of how it ended. */
    fun outcome(result: RoundResult): String = when (result) {
        is RoundResult.Outcome -> (result.outcome as? TurnOutcome.Failure)?.evidence?.message
            ?: result.outcome::class.simpleName.orEmpty()
        is RoundResult.Ended -> "Ended"
    }

    private fun call(id: String, name: String, source: String): GatewayCustomCall = GatewayCustomCall(
        id,
        name,
        source,
        buildJsonObject {
            put("type", if (name == "exec") "custom_tool_call" else "function_call")
            put("call_id", id); put("name", name)
            put(if (name == "exec") CODE_MODE_FIELD_INPUT else "arguments", source)
        },
    )
}
