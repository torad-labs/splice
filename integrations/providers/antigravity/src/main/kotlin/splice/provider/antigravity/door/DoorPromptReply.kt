package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.provider.antigravity.AGY_PROMPT_REFUSED_MSG
import splice.provider.antigravity.AGY_SIGN_IN
import splice.provider.antigravity.AUTH_REQUIRED

/** Decodes the terminal JSON-RPC reply to an ACP prompt, including its final usage when available. */
internal object DoorPromptReply {
    /** Whether agy gave the prompt up because each reply it wrote came out broken, which another try can mend. A reply
     *  its safety filters blocked is worded otherwise, and stands. */
    fun isBroken(result: DoorAgyTurnResult): Boolean =
        result is DoorAgyTurnResult.Failed && BROKEN_REPLY in result.message

    fun read(msg: JsonObject, previousInput: Long, previousOutput: Long): DoorAgyTurnResult {
        val error = msg["error"] as? JsonObject
        if (JsonScalars.int(error, "code") == AUTH_REQUIRED) {
            return DoorAgyTurnResult.Failed(AGY_SIGN_IN, signedOut = true)
        }
        if (error != null) {
            return DoorAgyTurnResult.Failed(JsonScalars.str(error, "message") ?: "agy prompt failed")
        }
        val result = msg["result"] as? JsonObject
        val stop = JsonScalars.str(result, "stopReason")
        val usage = result?.get("usage") as? JsonObject
        val terminal = classifyStopReason(stop, previousInput, previousOutput)
        if (terminal !is DoorAgyTurnResult.Completed) return terminal
        return withCache(terminal, usage)
    }

    private fun withCache(
        terminal: DoorAgyTurnResult.Completed,
        usage: JsonObject?,
    ): DoorAgyTurnResult.Completed {
        val input = counter(usage, "inputTokens", "input_tokens")
        val output = counter(usage, "outputTokens", "output_tokens")
        val read = counter(usage, "cachedReadTokens", "cacheReadInputTokens", "cache_read_input_tokens")
        val write = counter(usage, "cachedWriteTokens", "cacheCreationInputTokens", "cache_creation_input_tokens")
        // agy's ACP split has fresh input. An explicit inclusive total or live context gauge already counts the cache.
        val total = counter(usage, "totalTokens", "total_tokens")
        val context = when {
            input == null -> terminal.inputTokens
            output != null && total == input + output -> input
            else -> input + (read ?: 0) + (write ?: 0)
        }
        return terminal.copy(
            inputTokens = context,
            outputTokens = output ?: terminal.outputTokens,
            measuredInput = input != null,
            measuredOutput = output != null,
            cachedReadTokens = read,
            cachedWriteTokens = write,
        )
    }

    private fun counter(usage: JsonObject?, vararg keys: String): Long? {
        return keys.firstNotNullOfOrNull { JsonScalars.long(usage, it) }?.takeIf { it >= 0 }
    }

    /** L3 honest failure classification of ACP `stopReason`: only `end_turn` ends clean and only `max_tokens` ends
     *  truncated; cancelled, refused, max_turn_requests, missing, or unknown reasons fail honestly. */
    private fun classifyStopReason(stop: String?, input: Long, output: Long): DoorAgyTurnResult =
        when (AcpStopReason.entries.firstOrNull { it.wire == stop }) {
            AcpStopReason.END_TURN -> DoorAgyTurnResult.Completed(false, false, input, output)
            AcpStopReason.MAX_TOKENS -> DoorAgyTurnResult.Completed(false, true, input, output)
            AcpStopReason.CANCELLED -> DoorAgyTurnResult.Failed("agy prompt cancelled")
            AcpStopReason.REFUSAL -> DoorAgyTurnResult.Failed(AGY_PROMPT_REFUSED_MSG)
            AcpStopReason.MAX_TURN_REQUESTS -> DoorAgyTurnResult.Failed("agy prompt stopped: max_turn_requests")
            null -> DoorAgyTurnResult.Failed(
                if (stop.isNullOrBlank()) {
                    "agy prompt ended without stopReason"
                } else {
                    "agy prompt ended with stopReason \"$stop\""
                },
            )
        }
}

private const val BROKEN_REPLY = "A response attempt was discarded"

/** ACP `session/prompt` stop reasons as names this driver reads; lowercased enum names avoid repeating wire terminal
 *  literals outside SseEmitter (kt-l3-end-turn-literal). */
private enum class AcpStopReason {
    END_TURN,
    MAX_TOKENS,
    MAX_TURN_REQUESTS,
    REFUSAL,
    CANCELLED,
    ;

    val wire: String = name.lowercase()
}
