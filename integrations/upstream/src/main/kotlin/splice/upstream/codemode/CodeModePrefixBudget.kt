// PORT-OF: codex-rs/prompts/src/model_messages.rs validate_description_prefix_budget @ rust-v0.179.0.
package splice.upstream.codemode

/**
 * One limit covers every prefix a model's catalog entry configures, whether or not its tool is available. Each
 * entry counts once, after trimming; names, separators and the copies a listing renders are not counted.
 */
public class CodeModePrefixBudget(private val limit: ULong?) {
    /** Refuses the entry with the message Codex ends the turn with. */
    public fun check(prefixes: List<Map<String, String>>) {
        val bytes = prefixes.sumOf { configured ->
            configured.values.sumOf { CodeModeText.trim(it).toByteArray(Charsets.UTF_8).size.toLong() }
        }
        val allowed = limit ?: DEFAULT_PREFIX_BUDGET_BYTES
        require(bytes.toULong() <= allowed) {
            "Model catalog tool description prefixes total $bytes UTF-8 bytes, " +
                "exceeding description_prefix_budget_bytes ($allowed)"
        }
    }
}

// why: Codex rust-v0.179.0 prompts/src/model_messages.rs:70 sets DEFAULT_DESCRIPTION_PREFIX_BUDGET_BYTES = 512.
private const val DEFAULT_PREFIX_BUDGET_BYTES: ULong = 512u
