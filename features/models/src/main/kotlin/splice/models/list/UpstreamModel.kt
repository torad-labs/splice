// NEW: 2026-09-22 (split from UpstreamRoster.kt in Wave 6-A) — what a PROVIDER publishes about the models
// it serves, and the outcome types of asking a provider for its model list.
package splice.models.list

import kotlinx.serialization.json.JsonObject
import splice.core.model.ListedRows
import splice.core.model.ModelRates
import splice.core.model.ModelRuntimeMetadata

/** One model as the PROVIDER describes it. Every field but [id] is optional because the endpoints
 *  disagree on what they publish: xAI gives a window and aliases, Moonshot a window and a display
 *  name, DeepSeek an id and nothing else. An absent window is "not published", never zero. */
internal data class UpstreamModel(
    public val fields: JsonObject,
    public val label: String = "",
    public val window: UpstreamWindow = UpstreamWindow(),
    public val aliases: List<String> = emptyList(),
    /** Why the ENDPOINT says this model cannot serve a Claude Code turn, or null when it says
     *  nothing against it. Only an affirmative statement counts (see [UpstreamRosterParser]): a row
     *  that publishes no capabilities at all is not presumed unusable. */
    public val unusable: String? = null,
    /** The card the endpoint lists for it, per million tokens ([ListedPricing]), or null (V4-438). */
    public val rates: ModelRates? = null,
    /** The endpoint's `tool_mode` for it (the Codex backend: `code_mode_only` for the models it trains on the
     *  one-`exec` surface), or null when it publishes none (V4-441). */
    public val runtimeMetadata: ModelRuntimeMetadata = ModelRuntimeMetadata(),
) {
    public val id: String = ListedRows.id(fields).orEmpty()

    public val toolMode: String? get() = runtimeMetadata.toolMode
    public val supportsImageDetailOriginal: Boolean get() = runtimeMetadata.supportsImageDetailOriginal
    public val modelMessages: JsonObject? get() = runtimeMetadata.modelMessages
    public val useResponsesLite: Boolean get() = runtimeMetadata.useResponsesLite

    /** The id and every spelling the endpoint says resolves to it. */
    public val spellings: List<String> get() = listOf(id) + aliases
}

/** The context windows an endpoint publishes for one model. An absent number is "not published", never zero. */
internal data class UpstreamWindow(
    val context: Long? = null,
    /** The largest window the endpoint accepts as an override, above its default [context]
     *  (the Codex backend's `max_context_window`: 872000 for gpt-6-astra against a 272000 default). */
    val maxContext: Long? = null,
)

/** What asking a provider for its model list yielded. Three outcomes, never collapsed into two: a
 *  dialect that publishes no list and an endpoint that refused to serve one have different fixes. */
internal sealed class UpstreamRoster {
    /** The endpoint answered with a list. May legitimately be empty. */
    data class Published(public val models: List<UpstreamModel>) : UpstreamRoster()

    /** This provider shape has no list to ask for; [reason] says why, in the operator's terms. */
    data class Unpublished(public val reason: String, public val miss: RosterMiss) : UpstreamRoster()

    /** There is a list, and it could not be read: unreachable, refused, or not a model list. */
    data class Unreadable(public val detail: String, public val miss: RosterMiss) : UpstreamRoster()
}

/** Why a provider's list was not had, by what can bring it. The daemon asks a missed list again a beat later only when
 *  asking again can: an endpoint that did not answer. Asked again, the others answer the same way until a credential
 *  or splice.toml changes, and the daemon rereads credentials on a beat of their own. */
public enum class RosterMiss {
    /** Not asked: the provider is configured not to be (a local runtime with discovery off, no static base_url), or the
     *  request cannot be made (a URL that does not parse, a header the client refuses). */
    NOT_ASKED,

    /** No credential to ask with, or the endpoint refused the one sent (HTTP 401, 403). */
    CREDENTIAL,

    /** The endpoint did not answer, or answered that it cannot now: no answer in time, nothing listening, a connection
     *  that failed, HTTP 5xx or 429. */
    ENDPOINT,

    /** The endpoint answered with no list this parser reads: another HTTP status, a body that is not a model list. */
    NOT_A_LIST,
}
