package splice.dialect.responses.request

import splice.core.wire.ThinkingConfig
import splice.dialect.responses.ResponsesReasoningQuirks

/** Provider-defined effort levels, with the Responses visibility floor and per-model ceiling. */
internal class ResponsesEffort(private val rules: ResponsesReasoningQuirks) {
    private val vocabulary = rules.effortVocabulary

    fun normalize(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { vocabulary.normalize(it.lowercase()) }

    fun resolve(requested: String?, thinking: ThinkingConfig?, opts: BuildOptions): String? {
        // An explicit "none" is a choice; disabling the thinking display only removes the budget pick.
        if (requested == "none") return requested
        val effort = requested
            ?: thinking?.takeUnless { it.disabled }?.budgetTokens?.let(vocabulary::fromBudget)
            ?: normalize(opts.reasoning.effort)
            ?: "high"
        val visible = if (!opts.reasoning.display.isOff && effort == "minimal") "low" else effort
        val floored = vocabulary.floor(visible)
        return if (floored == "max" && rules.effortMaxRejectModelRegex?.containsMatchIn(opts.models.upstream) == true) {
            "xhigh"
        } else {
            floored
        }
    }
}
