// NEW: V4-220 item 3 (2026-09-25) — why an add was refused, as a value each surface renders. The CLI
// prints its sentences after `splice add: ` byte for byte as before; the console's form names no flag
// (it has no --name to pass) and carries no em-dash (the console copy gate). One decision, two texts:
// AddPrepare and AddWrite decide, and neither surface can add a refusal the other does not render.
package splice.onboarding

/** A refusal decided before the first side effect. */
internal sealed class AddRefusal {
    /** The file holds [key] already, and the add cannot go onto it. */
    data class Held(val key: String, val problem: AddHeldProblem) : AddRefusal()

    /** The operator's file with the new tables appended does not parse; [detail] is SafeFailureText's. */
    data class Unparseable(val detail: String) : AddRefusal()

    data class NameRequired(val profile: String) : AddRefusal()

    data class BaseUrlRequired(val profile: String) : AddRefusal()

    /** A base URL carrying a quote, a backslash or a control character. */
    data object QuotedValue : AddRefusal()

    data class Models(val problem: AddModelProblem) : AddRefusal()

    /** A second provider [key] at the address of [provider], which signs in with a login rather than a key: a provider
     *  of its own would read the same login, so a second account is added to [provider] instead. */
    data class SecondLogin(val key: String, val provider: String) : AddRefusal()
}

/** Why an add cannot go onto the provider the file holds under its key. */
internal sealed class AddHeldProblem {
    /** It is another provider, or a head an older file still declares. */
    data object Taken : AddHeldProblem()

    /** It is the provider this add describes, and the add names no model to put on it. */
    data object NoNewModel : AddHeldProblem()

    /** It declares the model [id] already. */
    data class ModelTaken(val id: String) : AddHeldProblem()

    /** It does not serve the rows splice.toml declares for it, so a row would not add a model. */
    data object ModelsNotRows : AddHeldProblem()
}

/** What makes a row set refusable (AddModelRows.problem), or a prompted window that never became valid. */
internal sealed class AddModelProblem {
    data object None : AddModelProblem()

    data object Quoted : AddModelProblem()

    data object NonPositiveWindow : AddModelProblem()

    data class Repeated(val id: String) : AddModelProblem()

    /** Three answers to the TTY's window prompt that were not a positive integer; the CLI's only. */
    data class PromptedWindow(val id: String) : AddModelProblem()
}

/** What both surfaces say of a provider whose models are not its rows. */
private const val NOT_ROWS =
    "serves the models its server lists, or the one it pins, and not a list in splice.toml, so there is none to add to"

internal class AddRefusalText {

    /** The CLI's sentence, printed after `splice add: `. */
    fun cli(r: AddRefusal): String = when (r) {
        is AddRefusal.Held -> "'${r.key}' " + cliHeld(r.problem)
        is AddRefusal.Unparseable -> "the candidate topology does not parse: ${r.detail}"
        is AddRefusal.NameRequired -> "--name is required for '${r.profile}' (lowercase letters, digits, dashes)"
        is AddRefusal.BaseUrlRequired -> "--base-url is required for '${r.profile}'"
        AddRefusal.QuotedValue -> "values must not contain quotes"
        is AddRefusal.Models -> cliModels(r.problem)
        is AddRefusal.SecondLogin ->
            "'${r.provider}' is already in splice.toml and signs in with a login, so '${r.key}' would share it; " +
                "add a second account on splice's accounts page: splice console"
    }

    /** The console form's sentence: no flag, no em-dash. */
    fun console(r: AddRefusal): String = when (r) {
        is AddRefusal.Held -> "'${r.key}' " + consoleHeld(r.problem)
        is AddRefusal.Unparseable -> "The new provider does not parse together with your splice.toml: ${r.detail}"
        is AddRefusal.NameRequired -> "'${r.profile}' needs a name: lowercase letters, digits and dashes."
        is AddRefusal.BaseUrlRequired -> "'${r.profile}' needs a base URL."
        AddRefusal.QuotedValue -> "The base URL must not contain quotes."
        is AddRefusal.Models -> consoleModels(r.problem)
        is AddRefusal.SecondLogin ->
            "'${r.provider}' is already added and signs in with a login; add a second account to it on Accounts."
    }

    /** The editable input an opening refusal names, independent of either surface's sentence. */
    fun field(r: AddRefusal): String? = when (r) {
        is AddRefusal.Held -> heldField(r.problem)
        is AddRefusal.NameRequired -> "name"
        is AddRefusal.BaseUrlRequired -> "base_url"
        is AddRefusal.Models -> "models"
        is AddRefusal.Unparseable, AddRefusal.QuotedValue, is AddRefusal.SecondLogin -> null
    }

    private fun heldField(p: AddHeldProblem): String = when (p) {
        AddHeldProblem.Taken, AddHeldProblem.NoNewModel -> "name"
        is AddHeldProblem.ModelTaken, AddHeldProblem.ModelsNotRows -> "models"
    }

    /** The CLI's line after the file's path: nothing was written. */
    fun cliStale(r: AddWritten.Refused): String = when (r) {
        AddWritten.Changed -> "changed while this add was running; rerun"
        is AddWritten.Unreadable -> "could not be read again (${r.detail}); nothing written"
    }

    /** The console's sentence for the same refusal, naming the file. */
    fun consoleStale(path: String, r: AddWritten.Refused): String = when (r) {
        AddWritten.Changed -> "$path changed while this add was open, so nothing was saved; open the add again."
        is AddWritten.Unreadable -> "$path could not be read again (${r.detail}), so nothing was saved."
    }

    private fun cliHeld(p: AddHeldProblem): String = when (p) {
        AddHeldProblem.Taken -> "is already in splice.toml; pick another --name"
        AddHeldProblem.NoNewModel ->
            "is already in splice.toml; pass --model to add a model to it, or pick another --name"
        is AddHeldProblem.ModelTaken -> "already has the model '${p.id}' in splice.toml"
        AddHeldProblem.ModelsNotRows -> NOT_ROWS
    }

    private fun consoleHeld(p: AddHeldProblem): String = when (p) {
        AddHeldProblem.Taken, AddHeldProblem.NoNewModel -> "is already configured; pick another name."
        is AddHeldProblem.ModelTaken -> "already has the model '${p.id}'."
        AddHeldProblem.ModelsNotRows -> "$NOT_ROWS."
    }

    private fun cliModels(p: AddModelProblem): String = when (p) {
        AddModelProblem.None -> "no models: pass --model <id>:<context_window> (repeatable)"
        AddModelProblem.Quoted -> "model ids must not contain quotes"
        AddModelProblem.NonPositiveWindow -> "context windows must be positive: --model ID:WINDOW"
        is AddModelProblem.Repeated -> "model '${p.id}' is given more than once"
        is AddModelProblem.PromptedWindow -> "context window for ${p.id} must be a positive integer (tokens)"
    }

    private fun consoleModels(p: AddModelProblem): String = when (p) {
        AddModelProblem.None -> "Add at least one model, with its context window."
        AddModelProblem.Quoted -> "Model ids and labels must not contain quotes."
        AddModelProblem.NonPositiveWindow -> "Each context window must be a positive number of tokens."
        is AddModelProblem.Repeated -> "The model '${p.id}' is listed more than once."
        is AddModelProblem.PromptedWindow -> "The context window for ${p.id} must be a positive number of tokens."
    }
}
