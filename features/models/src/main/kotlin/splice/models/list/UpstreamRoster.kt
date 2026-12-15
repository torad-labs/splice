// NEW: 2026-09-22 — what a PROVIDER publishes about the models it serves, and how that answer
// compares to the rows splice.toml declares for it.
//
// WHY THIS EXISTS. Every picker row on every head is hand-authored TOML, and until now nothing ever
// compared it to the endpoint. That hides three different failures behind one silence:
//   * a model the vendor shipped is invisible until a human reads the release notes — grok-4.7 was
//     served by api.x.ai for twenty days before anyone noticed it was missing from the picker;
//   * a row whose declared window is ABOVE the model's real ceiling turns graceful compaction into a
//     hard upstream rejection (the splice.toml xai banner warns about exactly this in prose, and
//     prose is not a check);
//   * a row the vendor retired keeps its place in the picker and 400s every turn chosen on it.
// All three are one question — "what does this backend actually serve?" — and every remote provider
// configured here answers it (measured 2026-09-22): the openai-chat dialect at `{base}/models`, the
// anthropic-passthrough dialect at `{base}/v1/models`.
//
// Parsing and comparison stay pure. ModelsHttp owns the socket boundary and supplies the body.
//
// THE COMPARISON IS NOT A COPY. splice's rows carry decisions the endpoint cannot supply and must
// not overwrite: catalog ORDER is the slot assignment, a `[1m]`/`[500k]` tier row is a splice
// spelling that exists upstream only as its bare id, and a window BELOW the real ceiling is a
// deliberate cap (grok-4.3 is declared 256k against a 1M ceiling). So a declared window under the
// published one is reported as CAPPED — a fact, not a fault — and only a window OVER it is red.
//
// AND THE DAEMON NOW ACTS ON THE ANSWER (later on 2026-09-22). The operator wanted splice to probe
// the head endpoint for available models instead of having them hardcoded in the toml file. At start the daemon asks the same URL (splice.models.discovery.ModelDiscovery) and every
// NEW model below joins the picker with no row — still never overwriting a declared one, for the
// reasons above. EXCLUDED is what stays out, and says why.
package splice.models.list

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.model.ModelEntry
import splice.core.model.ModelListing
import splice.core.model.ModelRates
import splice.core.model.ModelRuntimeMetadata
import splice.core.model.ModelTierSuffix
import splice.core.model.ServiceTier
import splice.core.topology.ModelDiscoveryConfig
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText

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
    public val id: String = JsonScalars.str(fields, "id") ?: JsonScalars.str(fields, "slug").orEmpty()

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

/** A model-list body to [UpstreamRoster]. Accepts the two envelopes in the wild — `{"data": [...]}`
 *  (OpenAI's shape, which Moonshot and DeepSeek also serve) and `{"models": [...]}` — plus a bare
 *  array, which a `models_url` pointing at a vendor's own shape can answer with — and reads each
 *  row through an alias chain, because `id`/`slug`, `display_name`/`name` and
 *  `context_length`/`context_window`/`max_context_length` are all the same field under four vendors. */
internal class UpstreamRosterParser(private val json: Json = Json { ignoreUnknownKeys = true }) {

    /** [url] appears only in the failure sentence, so an operator can see WHICH endpoint misbehaved. */
    public fun parse(body: String, url: String): UpstreamRoster =
        // The failure is not collapsed: it is rendered into the Unreadable detail below, which is the
        // operator-facing sentence this whole branch exists to produce.
        Cancellables.runCatchingCancellable { rows(json.parseToJsonElement(body)) }.fold(
            onSuccess = { rows -> rows?.let { listed(it, url) } ?: notAList("$url answered without a model list") },
            onFailure = { notAList("$url did not answer with JSON (${SafeFailureText.render(it)})") },
        )

    private fun notAList(detail: String) = UpstreamRoster.Unreadable(detail, RosterMiss.NOT_A_LIST)

    /** The rows array under either envelope key, or the body itself when it is a bare array; null when
     *  it is neither. An element that is not an object stays in, as a row with no id. */
    private fun rows(root: JsonElement): List<JsonObject>? {
        val array = root as? JsonArray ?: (root as? JsonObject)?.let { it["data"] ?: it["models"] } as? JsonArray
        return array?.map { it as? JsonObject ?: JsonObject(emptyMap()) }
    }

    /** A row with no id cannot be picked, so it is left out. A list with rows and NO id among them is a
     *  schema this parser does not read, never an endpoint that serves nothing: read as empty, it would
     *  replace the list the head last kept and shrink its picker to splice.toml's rows. */
    private fun listed(rows: List<JsonObject>, url: String): UpstreamRoster {
        val models = rows.map(::model).filter { it.id.isNotBlank() }
        return if (rows.isNotEmpty() && models.isEmpty()) {
            notAList("$url listed ${rows.size} rows, none with an id or slug this parser reads")
        } else {
            UpstreamRoster.Published(models)
        }
    }

    internal fun model(row: JsonObject): UpstreamModel = UpstreamModel(
        fields = row,
        label = JsonScalars.str(row, "display_name")?.takeIf(String::isNotBlank)
            ?: JsonScalars.str(row, "name").orEmpty(),
        window = UpstreamWindow(
            context = JsonScalars.firstLong(
                row,
                "context_length",
                "context_window",
                "max_context_length",
                "max_input_tokens",
            ),
            maxContext = JsonScalars.firstLong(row, "max_context_window", "max_input_tokens"),
        ),
        aliases = strings(row["aliases"]),
        unusable = unusable(row),
        rates = ListedPricing.of(row),
        runtimeMetadata = ModelRuntimeMetadata(
            supportsImageDetailOriginal = row["supports_image_detail_original"] == JsonPrimitive(true),
            modelMessages = ModelMessagesInput.of(row),
            useResponsesLite = row["use_responses_lite"] == JsonPrimitive(true),
            toolMode = JsonScalars.str(row, "tool_mode"),
            serviceTiers = serviceTiers(row),
            listing = listing(row),
        ),
    )

    /** What the row says of the model in words and of its reasoning, in the forms endpoints use (measured
     *  2026-11-20): the ChatGPT backend's `supported_reasoning_levels: [{ effort }]` beside `default_reasoning_level`,
     *  Anthropic's `capabilities.effort.<level>.supported`, the plain lists of [LEVEL_LISTS], and a row that says it
     *  reasons and names no level (Moonshot's `supports_reasoning`, OpenRouter's `supported_parameters` naming
     *  `reasoning`). A row that says nothing lists no levels: none is presumed. */
    private fun listing(row: JsonObject): ModelListing {
        val named = (row["supported_reasoning_levels"] as? JsonArray).orEmpty()
            .mapNotNull { JsonScalars.str(it as? JsonObject, "effort") ?: JsonScalars.str(it) }
        val options = (under(row, "thinking.effort_options") as? JsonArray).orEmpty()
            .mapNotNull { JsonScalars.str(it as? JsonObject, "id") }
        val capable = (under(row, "capabilities.effort") as? JsonObject).orEmpty()
            .filterValues { (it as? JsonObject)?.get("supported") == JsonPrimitive(true) }.keys.toList()
        val efforts = (listOf(named, capable, options) + LEVEL_LISTS.map { strings(under(row, it)) })
            .firstOrNull { it.isNotEmpty() }.orEmpty()
        val says = row["supports_reasoning"] == JsonPrimitive(true) ||
            under(row, "capabilities.effort.supported") == JsonPrimitive(true) ||
            "reasoning" in strings(row["supported_parameters"])
        return ModelListing(
            description = JsonScalars.str(row, "description").orEmpty(),
            efforts = efforts,
            defaultEffort = DEFAULT_LEVELS.firstNotNullOfOrNull { JsonScalars.str(under(row, it)) },
            reasons = efforts.isNotEmpty() || says,
            // The provider's model instructions are consumed by ModelMessagesInput, not model-list metadata.
            source = JsonObject(row - setOf("model_messages", "base_instructions")),
        )
    }

    /** The element at a dotted [path] of [row], or null where any step of it is missing. */
    private fun under(row: JsonObject, path: String): JsonElement? =
        path.split('.').fold<String, JsonElement?>(row) { at, key -> (at as? JsonObject)?.get(key) }

    /** gpt-speed: the speed tiers a row lists (`service_tiers: [{ id, name, description }]`, the ChatGPT backend's
     *  shape). A tier with no id cannot be asked for, so it is left out. */
    private fun serviceTiers(row: JsonObject): List<ServiceTier> =
        (row["service_tiers"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { tier ->
            JsonScalars.str(tier, "id")?.takeIf(String::isNotBlank)?.let { id ->
                ServiceTier(id, JsonScalars.str(tier, "name").orEmpty(), JsonScalars.str(tier, "description").orEmpty())
            }
        }

    /** What the row itself says against serving a Claude Code turn, in the three forms endpoints use
     *  (all measured 2026-09-22). Absence of a field is never a verdict: xAI, Moonshot and DeepSeek
     *  publish no capabilities at all, and presuming them unusable would empty their pickers.
     *   - `visibility = "hide"` — the Codex backend's own "not for a picker" (gpt-reserve,
     *     codex-auto-review); codex-rs hides the same rows.
     *   - output modalities without "text", top level (xAI's language-models list) or under
     *     `architecture` (OpenRouter) — an image or audio model has nothing to say in a transcript.
     *   - `supported_parameters` without "tools" (OpenRouter) — every Claude Code turn carries tools,
     *     and a model that takes none refuses the request. */
    private fun unusable(row: JsonObject): String? {
        val architecture = row["architecture"] as? JsonObject
        val outputs = strings(row["output_modalities"] ?: architecture?.get("output_modalities"))
        val parameters = row["supported_parameters"] as? JsonArray
        return when {
            JsonScalars.str(row, "visibility") == "hide" -> "the endpoint hides it from pickers"
            outputs.isNotEmpty() && "text" !in outputs -> "it produces no text (${outputs.joinToString("+")})"
            parameters != null && "tools" !in strings(parameters) -> NO_TOOLS
            else -> null
        }
    }

    private fun strings(element: JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull { JsonScalars.str(it) }
}

/** How one declared row stands against what the provider publishes. */
internal enum class RosterVerdict {
    /** The endpoint serves this id and agrees with (or says nothing about) its declared window. */
    SERVED,

    /** The endpoint serves it with a LARGER window than this row declares — a deliberate cap. */
    CAPPED,

    /** The declared window is ABOVE the published ceiling: the compactor will overrun it. */
    OVER_CEILING,

    /** The endpoint does not list this id under any spelling: every turn chosen on it is refused. */
    UNSERVED,

    /** The endpoint serves a model no row declares; the daemon discovers it into the picker. */
    NEW,

    /** The endpoint serves a model no row declares, and it stays out of the picker: the endpoint
     *  says it cannot run a turn, the provider's `discovery` filter excludes it, or the provider is a
     *  local runtime, whose list names a file rather than a model. */
    EXCLUDED,
}

/** One row of the comparison. [declaredWindow] is null for a NEW model, [upstreamWindow] is null
 *  whenever the endpoint publishes no window for it. */
internal data class RosterRow(
    public val id: String,
    public val verdict: RosterVerdict,
    public val declaredWindow: Long? = null,
    public val upstreamWindow: Long? = null,
    public val note: String = "",
)

/** splice.toml's rows against the endpoint's, in both directions.
 *
 *  BOTH DIRECTIONS IS THE POINT. A comparison that only walked the declared rows could never report
 *  the model the vendor shipped this morning, which is the question that starts every one of these
 *  investigations; one that only walked the endpoint could never report the retired row that 400s. */
internal class RosterDiff {

    /** [authoritative] says the local runtime's list is one it serves from (Ollama, LM Studio, vLLM): there an unlisted
     *  row is the refused turn boot names, as on a remote provider, so splice models agrees with boot (spec §10).
     *  [local] is the provider's own `isLocal`, and it changes ONE verdict: a user-managed runtime
     *  publishes the file it loaded (llama-server lists the .gguf path) and serves THAT model
     *  whatever id the request names — measured 2026-09-22, a turn on the declared `bonsai-2-27b`
     *  was answered by the listed gguf. So an unlisted id is a naming difference there, not the
     *  refused turn it would be on a remote provider, and reporting it as a fault would train the
     *  operator to ignore the one verdict that means "this row cannot work". */
    public fun of(
        declared: List<ModelEntry>,
        published: List<UpstreamModel>,
        local: Boolean = false,
        discovery: ModelDiscoveryConfig = ModelDiscoveryConfig(),
        authoritative: Boolean = false,
    ): List<RosterRow> {
        val bySpelling = published.flatMap { model -> model.spellings.map { it to model } }.toMap()
        // An untagged id names its `:latest` tag on a local runtime (Ollama lists `qwen3:latest` and serves `qwen3`).
        val listed = { id: String -> bySpelling[id] ?: bySpelling["$id:latest"].takeIf { local } }
        val declaredRows = declared.map { entry ->
            row(entry, listed(ModelTierSuffix.strip(entry.id)), local && !authoritative)
        }
        val claimed = declared.mapTo(HashSet()) { ModelTierSuffix.strip(it.id) }
        val newRows = published
            .filterNot { model -> model.spellings.any { it in claimed } }
            .map { model -> undeclared(model, local, discovery) }
        return declaredRows + newRows
    }

    /** A served model no row declares: discovered into the picker, or kept out and why — the same
     *  three reasons, in the same order, the daemon's discovery applies (ModelDiscovery). */
    private fun undeclared(model: UpstreamModel, local: Boolean, discovery: ModelDiscoveryConfig): RosterRow {
        val keptOut = when {
            local -> "a local runtime lists the file it loaded; declare a row to name it"
            model.unusable != null -> "kept out of the picker: ${model.unusable}"
            !discovery.admits(model.id) -> "kept out of the picker by this provider's discovery filter"
            else -> null
        }
        return RosterRow(
            id = model.id,
            verdict = if (keptOut == null) RosterVerdict.NEW else RosterVerdict.EXCLUDED,
            upstreamWindow = model.window.context,
            // A head with a `models` list offers only what it names, so a discovered model joins the
            // pickers of the heads that have none (Topology.modelsFor).
            note = keptOut ?: "discovered: joins the picker of every head with no models list",
        )
    }

    /** Split in two on the one question that decides everything below it — did the endpoint list
     *  this row at all — because a single function carrying both halves sat exactly at detekt's
     *  cyclomatic ceiling (2026-09-22). The verdicts are unchanged; only the seam is new. */
    private fun row(entry: ModelEntry, upstream: UpstreamModel?, local: Boolean): RosterRow =
        if (upstream == null) unmatched(entry, local) else matched(entry, upstream)

    /** The endpoint lists nothing under this id, under any spelling. On a remote provider that is
     *  the refused turn; on a local runtime it is a naming difference (see [of]). */
    private fun unmatched(entry: ModelEntry, local: Boolean): RosterRow {
        val bare = ModelTierSuffix.strip(entry.id)
        val note = if (local) {
            "the runtime lists no '$bare'; it serves the model it loaded whatever id is sent"
        } else {
            "the endpoint lists no model '$bare'; turns chosen on this row are refused upstream"
        }
        return RosterRow(
            id = entry.id,
            verdict = if (local) RosterVerdict.SERVED else RosterVerdict.UNSERVED,
            declaredWindow = entry.contextWindow,
            note = note,
        )
    }

    /** The endpoint serves this row, so the verdict is entirely about the WINDOW. */
    private fun matched(entry: ModelEntry, upstream: UpstreamModel): RosterRow {
        val ceiling = upstream.window.context
            ?: return RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                note = "served; the endpoint publishes no window, so this row's number is unchecked",
            )
        val aliased = aliasNote(entry.id, upstream)
        // A window between the default and the override ceiling is the vendor's sanctioned opt-in
        // (gpt-6-astra at 872000, measured served at 637k tokens on 2026-09-21), not an overrun.
        val accepted = maxOf(ceiling, upstream.window.maxContext ?: ceiling)
        return when {
            entry.contextWindow > accepted -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.OVER_CEILING,
                declaredWindow = entry.contextWindow,
                upstreamWindow = accepted,
                note = "the endpoint serves $accepted$aliased; compaction runs past what it accepts",
            )
            entry.contextWindow > ceiling -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = "the endpoint serves $ceiling by default and accepts up to $accepted$aliased; this row opts in",
            )
            entry.contextWindow < ceiling -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.CAPPED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = "the endpoint serves $ceiling$aliased; this row caps it",
            )
            else -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = if (aliased.isEmpty()) "" else "served$aliased",
            )
        }
    }

    /** " (→ <upstream id>)" when the declared row reached this model through an ALIAS, else "" —
     *  which spelling answered is the difference between a row an operator can verify at the vendor
     *  and one they cannot find there at all. */
    private fun aliasNote(declared: String, upstream: UpstreamModel): String =
        if (upstream.id == ModelTierSuffix.strip(declared)) "" else " (→ ${upstream.id})"
}

/** The verdict for a model whose `supported_parameters` omit tools. */
private const val NO_TOOLS = "it takes no tools, and every Claude Code turn sends them"

/** Where a row lists its reasoning levels as plain strings: xAI, Moonshot (Kimi) and DeepSeek, in that order. */
private val LEVEL_LISTS = listOf(
    "capabilities.reasoning_effort",
    "reasoning.effort.valid",
    "effort.supported_levels",
    "runtime.effort_levels",
)

/** Where a row names the level it runs at when none is asked for: the ChatGPT backend, then the same three. */
private val DEFAULT_LEVELS = listOf(
    "default_reasoning_level",
    "capabilities.default_reasoning_effort",
    "reasoning.effort.default",
    "effort.default_level",
    "runtime.default_effort",
)
