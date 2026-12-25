// NEW: v0.4.0 FEATURES.md §1 — the model rows `splice add` writes: `--model id:window` specs, the
// profile's own rows, or what the operator types in (TTY only), and what makes a row set refusable
// (empty, quotes, a non-positive window, a repeated id). Split from AddPrepare.kt (concentration,
// 2026-09-14).
package splice.onboarding

import splice.core.terminal.TerminalOutput

internal const val DEFAULT_WINDOW = 128_000L
private const val MAX_PROMPTED_MODELS = 8

// why: a mistyped context window is asked for again, never saved, and three misses end the question; enough for a
// slip, few enough that a person who does not know the number is not stuck. Setup's window question shares it.
public const val WINDOW_ATTEMPTS: Int = 3

/** A TOML value `splice add` will write bare: no quote, no backslash, no control character. */
internal val addValuePattern = Regex("[^\"\\\\\\p{Cntrl}]+")

internal class AddModelRows(private val output: TerminalOutput, private val prompt: AddPrompter) {

    /** The catalog keys models by id, so a repeated id would keep only the last window (review 2026-09-14). */
    fun problem(models: List<AddModel>, allowEmpty: Boolean = false): AddModelProblem? {
        val quoted = models.any { !addValuePattern.matches(it.id) || !addValuePattern.matches(it.label) }
        val duplicate = models.groupingBy { it.id }.eachCount().entries.firstOrNull { it.value > 1 }?.key
        return when {
            models.isEmpty() && !allowEmpty -> AddModelProblem.None
            quoted -> AddModelProblem.Quoted
            models.any { it.contextWindow <= 0 } -> AddModelProblem.NonPositiveWindow
            duplicate != null -> AddModelProblem.Repeated(duplicate)
            else -> null
        }
    }

    /** `--model id:window` rows, else empty for API-discovered cloud profiles, else the profile's own, else what the
     *  operator types in (TTY only) for custom/local endpoints. */
    fun resolve(args: AddArgs, profile: AddProfile): AddRows {
        val resolved = given(args, profile).ifEmpty { profile.models }
        if (resolved.isNotEmpty() || profile.policy.discoverModels) return AddRows.Resolved(resolved)
        val typed = mutableListOf<AddModel>()
        while (typed.size < MAX_PROMPTED_MODELS) {
            val id = prompt("model id (blank when done):", "")
            if (id.isEmpty()) break
            val window = window(id) ?: return AddRows.Refused(AddModelProblem.PromptedWindow(id))
            typed += AddModel(id, id, window)
        }
        return AddRows.Resolved(typed)
    }

    /** The `--model` rows alone. */
    fun given(args: AddArgs, profile: AddProfile): List<AddModel> = args.models.map { spec -> given(spec, profile) }

    /** One `--model` spec as a row: the profile's own when it names one, with the window given. */
    private fun given(spec: String, profile: AddProfile): AddModel {
        // A model id may itself carry colons (ollama: qwen3:4b), so the window is the LAST segment
        // and only when it is a number; a non-positive number is refused below, never defaulted.
        val window = spec.substringAfterLast(':', "").toLongOrNull()
        val id = if (window == null) spec else spec.substringBeforeLast(':')
        val own = profile.models.firstOrNull { it.id == id } ?: return AddModel(id, id, window ?: DEFAULT_WINDOW)
        return if (window == null) own else own.copy(contextWindow = window)
    }

    /** A blank answer takes the default (the prompter returns it); "32k", a decimal or a number past
     *  Long is asked again, never silently 128000 — the endpoint's model list does not validate a
     *  window, so a wrong one would be saved (review 2026-09-14). Three misses are null: the add refuses. */
    private fun window(id: String): Long? {
        repeat(WINDOW_ATTEMPTS) {
            val answer = prompt("context window for $id:", DEFAULT_WINDOW.toString())
            val window = answer.toLongOrNull()
            if (window != null && window > 0) return window
            output.line("  context window for $id must be a positive integer (tokens), not '$answer'")
        }
        return null
    }
}

/** [AddModelRows.resolve]'s answer: the rows, or the prompted window that never became valid. */
internal sealed class AddRows {
    data class Resolved(val models: List<AddModel>) : AddRows()

    data class Refused(val problem: AddModelProblem) : AddRows()
}
