// NEW: 2026-12-15 — the context windows a model-list row publishes, read under every name an endpoint gives them.
// Moved out of features/models' UpstreamRosterParser so `splice add`'s window check (features/configuration, which may
// not depend on the models feature) reads a row as discovery does. It read two of the four names, so an Anthropic
// row's `max_input_tokens` left every declared window unchecked.
package splice.core.model

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars

/** The windows a published model-list row states. An absent number is "not published", never zero. */
public object ListedWindows {
    /** The window [row] serves by default: `context_length`, `context_window`, `max_context_length` or Anthropic's
     *  `max_input_tokens`, the same field under four vendors; null when it names none. */
    public fun context(row: JsonObject): Long? =
        JsonScalars.firstLong(row, "context_length", "context_window", "max_context_length", "max_input_tokens")

    /** The largest window [row] accepts as an override, above its default (the Codex backend's `max_context_window`:
     *  872000 for gpt-6-astra against a 272000 default); null when it names none. */
    public fun max(row: JsonObject): Long? = JsonScalars.firstLong(row, "max_context_window", "max_input_tokens")

    /** The largest window a model takes: up to its [max] override where that is above its default [context], else the
     *  default. Discovery's verdict and `splice add`'s window check both refuse a declared window above it. */
    public fun accepted(context: Long, max: Long?): Long = maxOf(context, max ?: context)
}
