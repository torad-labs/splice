// NEW: gateway Responses. The door's models as Codex reads a model list: `{"models":[…]}`, one entry per model, which
// Codex (and the ChatGPT app, which runs it) asks `GET /gateway/v1/models?client_version=…` for at start and every few
// minutes. It is a projection of the one catalog every other list is (DoorCatalog), of the models whose provider's
// upstream takes a Responses request, which are the ones the gateway's Responses route serves.
//
// Codex takes the list whole or not at all: one entry missing a field it requires, or carrying a value it does not
// know in a field of fixed values, and it drops the list without a word and shows only the models it ships with. So
// one writer fills every entry, every required field of an entry is always written, and a row a provider wrote is
// passed on without the values that would cost the list (CodexRowValues).
//
// What a model is comes from its provider. A provider whose own list is in Codex's shape (the ChatGPT backend's) has
// its row passed on, its instructions included, so Codex runs the model as it would on that backend; only the id, the
// name, the place in the list and whether it is shown are the door's. Another provider's model gets the
// required fields from what the catalog knows of it and the values Codex's own models carry.
//
// Codex merges a served list into the list it ships with, by id. So a model Codex ships that is not in the door's list
// under that id is listed here as hidden, or it would sit in the picker and be refused when picked. Where the door
// serves that model under another id, the hidden entry is the model's own, so a request Codex makes by the shipped id
// on its own (it names a small model for a thread's title) still knows the model it runs.
package splice.desktop.catalog

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.model.ModelTierSuffix
import splice.core.util.JsonScalars

internal class CodexModelList {
    private val values = CodexRowValues()

    /** [door] as Codex's list: the models that answer a Responses request, [first] (the caller's default) ahead of
     *  the rest since Codex starts a thread on the entry listed first, then each under the id its provider runs it
     *  as, hidden, then every other model Codex ships, hidden. */
    fun page(door: List<ServedModel>, first: String?): JsonObject {
        val shown = shown(door, first)
        val listed = shown.map { it.desktopId }.toSet()
        val own = shown.filter { it.canonicalId !in listed }.distinctBy { it.canonicalId }
        val shipped = CODEX_SHIPPED_SLUGS - listed - own.map { it.canonicalId }.toSet()
        val entries = shown.map { entry(it, it.desktopId, SHOWN) } +
            own.map { entry(it, it.canonicalId, HIDDEN) } +
            shipped.map(::unserved)
        // Codex orders its picker by priority, lowest first, and starts a thread on the first.
        val placed = entries.mapIndexed { at, row -> JsonObject(row + (PRIORITY to JsonPrimitive(at + 1))) }
        return buildJsonObject { put(CODEX_MODELS, JsonArray(placed)) }
    }

    /** The model of [door] a new thread starts on for a caller whose default is [first]: the one the list shows
     *  first. Null when no model of the door answers a Responses request. */
    fun leading(door: List<ServedModel>, first: String?): ServedModel? = shown(door, first).firstOrNull()

    /** The models of [door] that answer a Responses request, [first] ahead of the rest. */
    private fun shown(door: List<ServedModel>, first: String?): List<ServedModel> {
        val answering = door.filter { it.provider.responses != null }
        return answering.filter { leads(it, first) } + answering.filterNot { leads(it, first) }
    }

    private fun leads(model: ServedModel, first: String?): Boolean =
        first != null && (model.desktopId == first || model.canonicalId == ModelTierSuffix.strip(first))

    private fun entry(model: ServedModel, slug: String, visibility: String): Map<String, JsonElement> {
        val fact = model.fact
        val passed = fact.source?.takeIf(::codexShaped)?.let(values::taken).orEmpty()
        val row = LinkedHashMap<String, JsonElement>(passed - NOT_THE_DOORS)
        row[SLUG] = JsonPrimitive(slug)
        row[CODEX_DISPLAY_NAME] = JsonPrimitive(fact.label.ifBlank { slug })
        row[VISIBILITY] = JsonPrimitive(visibility)
        if (fact.description.isNotBlank()) row.putIfAbsent(CODEX_DESCRIPTION, JsonPrimitive(fact.description))
        if (fact.contextWindow > 0) row.putIfAbsent(CODEX_CONTEXT_WINDOW, JsonPrimitive(fact.contextWindow))
        row.putIfAbsent(REASONING_LEVELS, levels(fact.reasoningLevels))
        fact.defaultReasoningLevel?.takeIf { it.isNotBlank() }?.let { level ->
            row.putIfAbsent(CODEX_DEFAULT_LEVEL, JsonPrimitive(level))
        }
        val messages = messagesOf(model)
        messages?.let { row[MODEL_MESSAGES] = it }
        row[BASE_INSTRUCTIONS] = JsonPrimitive(JsonScalars.str(messages, INSTRUCTIONS_TEMPLATE).orEmpty())
        return row + REQUIRED.filterKeys { it !in row }
    }

    /** A model Codex ships that no provider in the door answers for: hidden, with the required fields and no more. */
    private fun unserved(slug: String): Map<String, JsonElement> = REQUIRED + mapOf(
        SLUG to JsonPrimitive(slug),
        CODEX_DISPLAY_NAME to JsonPrimitive(slug),
        VISIBILITY to JsonPrimitive(HIDDEN),
        REASONING_LEVELS to JsonArray(emptyList()),
        BASE_INSTRUCTIONS to JsonPrimitive(""),
    )

    /** A provider's row that is already an entry of Codex's list: it names the model as Codex does and says how
     *  Codex runs a shell on it, which no other list does. */
    private fun codexShaped(source: JsonObject): Boolean =
        JsonScalars.str(source, SLUG) != null && JsonScalars.str(source, SHELL_TYPE) != null

    /** The levels the catalog lists, each as Codex lists one. Codex keeps a level it has no name for, and the
     *  provider that listed it takes it. */
    private fun levels(listed: List<String>): JsonArray =
        JsonArray(listed.filter { it.isNotBlank() }.map(values::level))

    /** The provider's own instructions for the model, which its list carried and the catalog keeps beside the row. */
    private fun messagesOf(model: ServedModel): JsonObject? =
        model.provider.catalog.live().models
            .firstOrNull { ModelTierSuffix.strip(it.id) == model.canonicalId }
            ?.listed?.modelMessages
}

private const val CODEX_MODELS = "models"
private const val SLUG = "slug"
private const val CODEX_DISPLAY_NAME = "display_name"
private const val VISIBILITY = "visibility"
private const val SHOWN = "list"
private const val HIDDEN = "hide"
private const val PRIORITY = "priority"
private const val CODEX_DEFAULT_LEVEL = "default_reasoning_level"
private const val MODEL_MESSAGES = "model_messages"
private const val INSTRUCTIONS_TEMPLATE = "instructions_template"
private const val BASE_INSTRUCTIONS = "base_instructions"
private const val TRUNCATION_TOKENS = 10_000

/** What a provider's row says that is not true of the door's entry: its place in the provider's own list, and the
 *  models the provider would move a person to, which the door lists under other ids or not at all. */
private val NOT_THE_DOORS = setOf(PRIORITY, "upgrade", "availability_nux")

/** The required fields a provider's row may not carry, with the values every model Codex 0.180 ships carries. */
private val REQUIRED: Map<String, JsonElement> = mapOf(
    SHELL_TYPE to JsonPrimitive("unified_exec"),
    CODEX_IN_API to JsonPrimitive(true),
    CODEX_VERBOSITY to JsonPrimitive(false),
    CODEX_TRUNCATION to buildJsonObject {
        put(TRUNCATION_MODE, "tokens")
        put(TRUNCATION_LIMIT, TRUNCATION_TOKENS)
    },
    CODEX_TOOLS to JsonArray(emptyList()),
)

/** The models Codex ships with, by id: its own list as `codex debug models` printed it for 0.180.0 on Jan 1, 2027.
 *  A Codex that ships a model not named here shows it in its picker until this list names it; the models a signed-in
 *  ChatGPT login lists are hidden without it, by the id that provider runs them as. */
private val CODEX_SHIPPED_SLUGS = setOf(
    "gpt-6.3-astra",
    "gpt-6.2-sol",
    "gpt-6.2-astra",
    "gpt-6-astra",
    "gpt-6.1-sol",
    "gpt-6.1-terra",
    "gpt-6-sol",
    "gpt-6-luna",
    "gpt-5.6-sol",
    "gpt-5.6-terra",
    "gpt-5.6-luna",
    "gpt-daybreak-blue-latest",
    "gpt-daybreak-red-latest",
    "gpt-5.5",
    "codex-auto-review",
)
