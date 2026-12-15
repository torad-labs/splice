// NEW: what a check of `splice add` reports, moved out of AddChecks.kt, which runs the checks: one check's row
// (AddCheck), what an endpoint did when a check asked it (AddFinding, AddCause), and what GET /models yielded
// (ListedModels).
package splice.configuration.add

import splice.core.model.ListedWindows
import splice.core.topology.Dialect

/** [detail] is the sentence the CLI prints and the log keeps. [finding] is what a check that asked an endpoint
 *  found, by name, for a page that words it itself and never matches the sentence. */
internal data class AddCheck(val name: String, val ok: Boolean, val detail: String, val finding: AddFinding? = null)

/** What an endpoint did when a check asked it: [cause] names it, [status] is the HTTP status it answered with and
 *  [at] the address asked. On the wire: `cause`, `http_status` and `at`, each absent when the check has none. */
internal data class AddFinding(val cause: AddCause, val status: Int? = null, val at: String? = null)

internal enum class AddCause(val wire: String) {
    /** Nothing answered at the address. */
    NO_ANSWER("no_answer"),

    /** The endpoint answered with a status other than 200. */
    HTTP_STATUS("http_status"),

    /** The endpoint answered with something that is no model list. */
    NO_LIST("no_list"),

    /** The endpoint's list leaves out a model the add names. */
    NOT_LISTED("not_listed"),
}

/** What GET /models yielded: the dialect has no list, the endpoint could not serve it, or the ids. */
internal sealed class ListedModels {
    data object Absent : ListedModels()

    /** [blocking] false is a list the add could not read but goes on without (the models the person entered stand). */
    data class Unreadable(
        val detail: String,
        val blocking: Boolean = true,
        val finding: AddFinding? = null,
    ) : ListedModels() {
        fun asCheck(): AddCheck = if (blocking) {
            AddCheck(MODELS_CHECK, false, "$detail; the model list could not be checked", finding)
        } else {
            AddCheck(MODELS_CHECK, true, "WARNING: $detail; the models you entered are used as given", finding)
        }
    }

    /** The dialect has a list but splice holds no credential of its own to ask for it with. */
    data object NoCredential : ListedModels()

    /** [ids] are the rows the endpoint lists. [aliases] maps another name a listed row answers to, one it lists under
     *  `aliases` or the undated one its dialect lists it under (Dialect.undated), to that row's id: a row declared
     *  under one is that listed model, as discovery reads it, and not a row of its own, so the count and the ids an add
     *  reports stay the endpoint's. [maxima] holds the largest window a row accepts as an override, where it names one
     *  (the Codex backend's max_context_window). */
    data class Listed(
        val ids: List<String>,
        val windows: Map<String, Long> = emptyMap(),
        val aliases: Map<String, String> = emptyMap(),
        val maxima: Map<String, Long> = emptyMap(),
    ) : ListedModels() {
        /** Whether [model] is listed, under its own id or another name a listed row answers to. */
        fun lists(model: String): Boolean = model in ids || model in aliases

        /** The window listed for [model], under its own id or the row its other name names. */
        fun window(model: String): Long? = windows[model] ?: aliases[model]?.let { windows[it] }

        /** The largest window [model] is served: its [window], or up to the override its row names above that, as
         *  discovery accepts it (ListedWindows.accepted). */
        fun ceiling(model: String): Long? =
            window(model)?.let { ListedWindows.accepted(it, maxima[model] ?: aliases[model]?.let(maxima::get)) }

        /** These rows with the other name [dialect] lists each under (Dialect.undated). Two snapshots of one model
         *  answer to one name, and the first listed keeps it; a name a row lists itself under keeps its row. */
        fun undated(dialect: Dialect): Listed = copy(
            aliases = aliases + ids
                .mapNotNull { id -> dialect.undated(id)?.takeIf { it !in ids && it !in aliases }?.let { it to id } }
                .distinctBy { it.first },
        )
    }

    /** These windows with a local runtime's own [served] ones over them: Ollama and LM Studio leave the window out of
     *  /v1/models, so without them every local row read "unchecked". */
    fun withServed(served: Map<String, Long>): ListedModels = if (served.isEmpty()) {
        this
    } else {
        val known = this as? Listed ?: Listed(emptyList())
        known.copy(windows = known.windows + served)
    }
}
