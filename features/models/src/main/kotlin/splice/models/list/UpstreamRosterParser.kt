// NEW: 2026-09-22 (split from UpstreamRoster.kt in Wave 6-A) — pure parser turning a provider's model-list
// HTTP body into an UpstreamRoster. ModelsHttp owns the socket boundary and supplies the body.
package splice.models.list

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.json.SpliceJson
import splice.core.model.ListedRows
import splice.core.model.ListedWindows
import splice.core.model.ModelListing
import splice.core.model.ModelRuntimeMetadata
import splice.core.model.ServiceTier
import splice.core.topology.Dialect
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText

/** A model-list body to [UpstreamRoster]. The rows, the names each answers to and their windows are read by core's
 *  rules (ListedRows, ListedWindows), the ones `splice add` reads a list by: either envelope or a bare array, `id` or
 *  `slug`, and each window under every name a vendor gives it. `display_name`/`name` and the rest are read here. */
internal class UpstreamRosterParser(private val json: Json = SpliceJson.ignoreUnknown) {

    /** [url] appears only in the failure sentence, so an operator can see WHICH endpoint misbehaved. When [dialect]
     *  is given, each row also carries the undated name that dialect lists its dated ID under (ListedRows.aliases). */
    public fun parse(body: String, url: String, dialect: Dialect? = null): UpstreamRoster =
        // The failure is not collapsed: it is rendered into the Unreadable detail below, which is the
        // operator-facing sentence this whole branch exists to produce.
        Cancellables.runCatchingCancellable { ListedRows.of(json.parseToJsonElement(body)) }.fold(
            onSuccess = { rows ->
                rows?.let { listed(it, url, dialect) } ?: notAList("$url answered without a model list")
            },
            onFailure = { notAList("$url did not answer with JSON (${SafeFailureText.render(it)})") },
        )

    private fun notAList(detail: String) = UpstreamRoster.Unreadable(detail, RosterMiss.NOT_A_LIST)

    /** A row with no id cannot be picked, so it is left out. A list with rows and NO id among them is a
     *  schema this parser does not read, never an endpoint that serves nothing: read as empty, it would
     *  replace the list the head last kept and shrink its picker to splice.toml's rows. */
    private fun listed(rows: List<JsonObject>, url: String, dialect: Dialect?): UpstreamRoster {
        val models = rows.map { model(it, dialect) }.filter { it.id.isNotBlank() }
        return if (rows.isNotEmpty() && models.isEmpty()) {
            notAList("$url listed ${rows.size} rows, none with an id or slug this parser reads")
        } else {
            UpstreamRoster.Published(models)
        }
    }

    internal fun model(row: JsonObject, dialect: Dialect? = null): UpstreamModel = UpstreamModel(
        fields = row,
        label = JsonScalars.str(row, "display_name")?.takeIf(String::isNotBlank)
            ?: JsonScalars.str(row, "name").orEmpty(),
        // The window names are core's (ListedWindows), so `splice add` checks a declared window against the same one.
        window = UpstreamWindow(context = ListedWindows.context(row), maxContext = ListedWindows.max(row)),
        aliases = ListedRows.aliases(row, dialect),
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
