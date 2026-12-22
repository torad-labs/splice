package splice.upstream.codemode

import kotlinx.serialization.json.JsonObject

/**
 * The limit on what one tool result can add to the conversation. Codex applies it when it records a result for the
 * model, after the script's own max_output_tokens, so a script can ask for less than this and never for more.
 */
public object NativeCodeModeHistory {
    public fun content(items: List<JsonObject>): List<JsonObject> =
        NativeCodeModeTruncation.inOrder(items, NATIVE_HISTORY_TOKENS)

    public fun text(value: String): String = NativeCodeModeTruncation.text(value, NATIVE_HISTORY_TOKENS)
}

// why: Codex rust-v0.179.0 records a tool result under the model's truncation_policy times 1.2
// (codex-utils-output-truncation::with_serialization_allowance), and gives notify() text the same limit
// (core/src/tools/code_mode/delegate.rs:476). Every model in its catalog sets that policy to 10,000 tokens.
private const val NATIVE_HISTORY_TOKENS: Int = 12_000
