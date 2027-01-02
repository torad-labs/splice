// NEW: 2026-11-20 — every list of models the door gives, read from the one model catalog published last
// (PublishedCatalog) and the door as it stands: Claude Desktop's gateway discovery (`GET /door/v1/models`), which fills
// its picker in Chat, Cowork and the Code tab, the terminal's picker and another machine's (the same rows), and the
// models `splice desktop` and `splice claude` name. What a model is (its name, description, reasoning levels, window)
// is its provider's, from the catalog; which provider runs it, under which id a client asks for it and whether its
// account is spent are the door's. A catalog model no provider in the door serves now is in none of them.
//
// Until Nov 20, 2026 these lists were built from the running heads at each call (DoorModels, LineupJson.models), with
// effort from two constants: every other lab's model said `xhigh` and every Claude model `max`, whatever its provider
// lists, and each lab's model took a Claude tier from a head's `model_slots`.
package splice.desktop.catalog

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import splice.client.desktop.DoorPickerRow
import splice.client.models.AnthropicTiers
import splice.core.model.CLAUDE_CODE_ONE_MILLION
import splice.core.model.ModelCatalog
import splice.core.model.ModelListWire
import splice.core.model.ModelTierSuffix
import splice.core.topology.desktop.DesktopConfig
import splice.core.usage.QuotaFullWindow
import splice.desktop.DoorProvider
import splice.desktop.record.DesktopPickerRow
import splice.models.catalog.CatalogModel

/** One catalog model as the door serves it now: its provider's facts ([fact]), the provider a turn on it runs on
 *  ([provider]), that provider's rows of it in the picker, one per window ([rows]), and the Claude model it is
 *  ([claude], null for another lab's). */
public data class ServedModel(
    public val fact: CatalogModel,
    public val provider: DoorProvider,
    public val rows: List<DoorModel>,
    public val claude: String?,
    /** The big Code-tab window of splice.toml's `[desktop]`, which [supports1m] is read against: the window a
     *  1M variant promises the model can fill. Claude Code's own million where no desktop table speaks. */
    public val millionWindow: Long = CLAUDE_CODE_ONE_MILLION,
    /** Whether `[desktop] code_window_1m` explicitly asks Desktop to advertise a 1M variant for non-Claude models. */
    public val explicitMillionBar: Boolean = false,
) {
    /** Upstream identity for policy and control, never the selector presented to a client. */
    public val canonicalId: String = ModelTierSuffix.strip(fact.id)

    /** The one canonical selector every door surface lists for this model. */
    public val desktopId: String by lazy {
        rows.firstNotNullOfOrNull { it.listedAs } ?: claude ?: provider.catalog.names.nameOf(fact.id)
    }

    /** Backward-compatible alias for [desktopId]. */
    public val gatewayId: String get() = desktopId

    /** Desktop offers the `[1m]` variant for Claude models (and non-Claude models only when `code_window_1m` is
     *  explicitly configured): non-Claude 1M models (`gem-4-*`, `dseek--*`) already advertise `max_input_tokens`
     *  natively and otherwise get a mismatched `[1m]` suffix under `modelPrefer1mContext: true`. */
    public val supports1m: Boolean get() = (claude != null || explicitMillionBar) && fact.contextWindow >= millionWindow
    public val prefer1m: Boolean get() = supports1m && hintedOnly

    /** Terminal discovery still recognizes the provider's explicit picker variants. */
    public val terminalSupports1m: Boolean get() = supports1m || rows.any(::millionRow)
    public val hintedOnly: Boolean get() = rows.all(::millionRow)

    /** Canonical picker id for [row], keeping any explicit window hint (`[1m]`). */
    public fun pickerId(row: DoorModel): String {
        val hint = row.upstream.removePrefix(ModelTierSuffix.strip(row.upstream))
        return if (hint.isEmpty()) desktopId else desktopId + hint
    }

    private fun millionRow(row: DoorModel): Boolean = row.upstream.endsWith(ONE_MILLION, ignoreCase = true)
}

public enum class ModelDiscovery {
    GATEWAY,
    DESKTOP,
    ;

    public fun id(model: ServedModel): String = model.desktopId
}

public class DoorCatalog(
    private val lineup: DesktopLineup,
    /** splice.toml's `[desktop]`, whose big window is the bar for a served model's 1M variant; Desktop's
     *  shipped pair for a list no desktop table speaks to (the terminal's own, a launch's). */
    private val codeWindows: DesktopConfig = DesktopConfig(),
) {
    private val tiers = AnthropicTiers()
    private val order = ClaudeOrder(tiers)

    /** Each live picker row joins only the published fact of its own provider and upstream model.
     *  Desktop-only providers have a separate listing; no regular client can select them. */
    public val gateway: PickerListing by lazy {
        val models = join(lineup.providers, lineup.listed, desktopOnly = false)
        val (claude, others) = models.partition { it.claude != null }
        PickerListing(lineup.providers, claude.sortedWith(order::newestFirst) + others, lineup.modelPolicy)
    }

    public val desktopOnly: PickerListing by lazy {
        val models = join(lineup.desktopOnly, lineup.desktopModels, desktopOnly = true)
        PickerListing(lineup.desktopOnly, models, lineup.modelPolicy)
    }

    public val served: List<ServedModel> get() = gateway.served

    /** Each tier's newest Claude model served: the one that tier's alias runs. */
    private val newest: Map<String, String> by lazy {
        served.mapNotNull { it.claude }.distinct()
            .groupBy { tiers.tierOf(it) }
            .mapNotNull { (tier, ids) -> tier?.let { it to ids.maxWith(order::newer) } }
            .toMap()
    }
    private val wire by lazy { DoorModelWire(tiers, newest) }
    private val listed = ModelListWire()

    /** The door's list, as any caller but Claude Desktop discovers it: one per id Desktop asks by, so a Claude model two
     *  providers serve is listed once, on the first. */
    public val door: List<ServedModel> by lazy { served.distinctBy { it.desktopId } }

    /** Claude Desktop's list: the door's, then the models of the providers only Desktop runs (desktop-antigravity),
     *  which are in this list alone. */
    public val desktop: List<ServedModel> by lazy {
        (door + desktopOnly.served).distinctBy { it.desktopId }
    }

    /** Both paths use the same model-list format, with the one canonical id and deduplicated aliases per model, in
     *  Anthropic's shape and OpenAI's at once (ModelListWire), so an OpenAI client pointed at the door reads the same
     *  list Claude Desktop and Claude Code do. */
    public fun discovery(
        first: String? = null,
        surface: ModelDiscovery = ModelDiscovery.GATEWAY,
    ): JsonObject {
        val rows = ordered(first, if (surface == ModelDiscovery.DESKTOP) desktop else door)
        val aliases = DoorModelAliases(lineup, rows)
        return listed.page(
            rows.map { listed.row(wire.discovered(it, surface.id(it), surface, aliases.of(it)), it.provider.key) },
        )
    }

    /** The door's models as a provider's own route lists them (server mode's OpenAI route, which sends a completion's
     *  body on to the provider's server as it came, so reads back none of the door's spellings): each by the id its
     *  provider runs it as ([ServedModel.canonicalId]), with no aliases, in both list shapes. */
    public val forwarded: List<JsonObject> by lazy {
        served.distinctBy { it.provider.key to it.canonicalId }.map { model ->
            listed.row(wire.discovered(model, model.canonicalId), model.provider.key)
        }
    }

    /** The door's models of one legacy head (whose own catalog is [headCatalog]), in both list shapes: each served model
     *  the head itself accepts, listed under the discovery-wrapped id that head's `/v1/messages` reads back. */
    public fun forHead(headCatalog: ModelCatalog): JsonObject {
        val live = headCatalog.live()
        val rows = served
            .filter { live.contains(it.canonicalId) }
            .distinctBy { it.canonicalId }
            .map { model -> listed.row(wire.discovered(model, live.wrap(model.canonicalId)), model.provider.key) }
        return listed.page(rows)
    }

    /** Desktop's list as [discovery] gives it, each row's id and name: what its picker holds after this discovery. */
    public fun desktopRead(first: String? = null): List<DesktopPickerRow> =
        ordered(first).map { DesktopPickerRow(it.desktopId, it.fact.label) }

    /** Desktop's model settings are a projection of this same gateway catalog. Desktop reads effort controls from
     *  these settings while discovery supplies descriptions; the names and order must match discovery exactly. */
    public fun inferenceModels(first: String?): JsonArray = DesktopModelSettings(tiers, newest).models(ordered(first))

    /** [list] (Desktop's, unless a caller names another): Claude's models first, newest to oldest, then the model whose rows hold [first] (Desktop's own
     *  default, `splice desktop on --model`) when it is another lab's, then the rest in their order. Desktop opens a
     *  new session on the first model it lists, so with a Claude model in the door that is the newest one. */
    private fun ordered(first: String?, list: List<ServedModel> = desktop): List<ServedModel> {
        val canonical = first?.let(lineup::canonicalId)
        val lead = first?.let { picked ->
            list.firstOrNull { model ->
                model.desktopId == canonical || model.rows.any { it.model == picked }
            }
        }
            ?.takeIf { it.claude == null }
            ?: return list
        val (claude, others) = list.partition { it.claude != null }
        return claude + lead + others.filterNot { it === lead }
    }

    /** A terminal session's picker, and another machine's: each served model's rows under its one canonical id,
     *  a row with a window hint beside one without named for its window too. A model whose account reads a plan window
     *  fully used stays listed, with the window marked beside its name as `splice status` writes it (`7d 100%`, Nov 17,
     *  2026): its provider still serves it, and the person sees before picking it that the account is spent. */
    public fun picker(): List<DoorPickerRow> = served.flatMap { model ->
        model.rows.map { row ->
            DoorPickerRow(model.pickerId(row), labelOf(model, row), row.provider, model.fact.description)
        }
    }

    /** Claude Desktop's list as `splice desktop --json` gives it: each model's id there, name and provider. */
    public fun desktopJson(): JsonArray = rowsJson(desktop.map { Listed(it.desktopId, it.fact.label, it.provider.key) })

    /** The picker as `splice claude --json` gives it: each row's canonical id, name and provider. */
    public fun pickerJson(): JsonArray = rowsJson(picker().map { Listed(it.model, it.label, it.command) })

    private fun rowsJson(rows: List<Listed>): JsonArray = buildJsonArray {
        rows.forEach { row ->
            addJsonObject {
                put("model", row.model)
                put("label", row.label)
                put("provider", row.provider)
            }
        }
    }

    private fun join(
        providers: List<DoorProvider>,
        rows: List<DoorModel>,
        desktopOnly: Boolean,
    ): List<ServedModel> {
        if (rows.isEmpty()) return emptyList()
        val byKey = providers.associateBy { it.key }
        val byModel = rows.groupBy { it.provider to ModelTierSuffix.strip(it.upstream) }
        return lineup.catalog.models.mapNotNull { fact ->
            val provider = byKey[fact.provider] ?: return@mapNotNull null
            val id = ModelTierSuffix.strip(fact.id)
            val variants = byModel[fact.provider to id] ?: return@mapNotNull null
            // Listed beside the local provider's own row of the same model, it is that gateway's, not the tier's.
            val beside = variants.any { it.besideAnother }
            val claude = if (desktopOnly || beside) null else tiers.modelOf(id)
            ServedModel(
                if (beside) fact.copy(label = "${fact.label} @${provider.key}") else fact,
                provider,
                variants,
                claude,
                codeWindows.millionVariantBar,
                explicitMillionBar = codeWindows.codeWindow1m != null,
            )
        }
    }

    /** [row]'s name: its provider's name for the model, with the window its hint names when the model has a row
     *  without one too, and its account's full window beside it. */
    private fun labelOf(model: ServedModel, row: DoorModel): String {
        val hint = row.upstream.removePrefix(ModelTierSuffix.strip(row.upstream))
        val window = if (hint.isEmpty() || model.rows.size == 1) "" else " (${hint.trim('[', ']').uppercase()})"
        val full = row.full ?: return model.fact.label + window
        val mark = if (full.window == QuotaFullWindow.FIVE_HOUR) FIVE_HOUR_MARK else SEVEN_DAY_MARK
        return "${model.fact.label}$window · $mark 100%"
    }
}

/** Orders Claude models newest-version first, and within one version by tier rank. */
private class ClaudeOrder(private val tiers: AnthropicTiers) {
    private val digits = Regex("\\d+")
    private val tierOrder = listOf("fable", "opus", "sonnet", "haiku")

    fun newestFirst(a: ServedModel, b: ServedModel): Int {
        val (x, y) = a.claude.orEmpty() to b.claude.orEmpty()
        return newer(y, x).takeIf { it != 0 } ?: (tierRank(x) - tierRank(y))
    }

    /** Which of two of Claude's models of one tier is newer, by the version numbers in their ids (`claude-opus-5-5`
     *  after `claude-opus-5`, `claude-opus-4-8`). */
    fun newer(a: String, b: String): Int {
        val (x, y) = version(a) to version(b)
        return x.zip(y).firstOrNull { (p, q) -> p != q }?.let { (p, q) -> p.compareTo(q) } ?: x.size.compareTo(y.size)
    }

    private fun tierRank(claude: String): Int =
        tierOrder.indexOf(tiers.tierOf(claude)).let { if (it < 0) tierOrder.size else it }

    private fun version(claude: String): List<Int> = digits.findAll(claude).map { it.value.toInt() }.toList()
}

/** A model as `splice desktop` and `splice claude` list it: the id asked by, its name and the provider that runs it. */
private data class Listed(val model: String, val label: String, val provider: String)

/** The window hint Claude Code holds a million-token window for. */
private const val ONE_MILLION = "[1m]"

// The windows a picker row names as fully used, as `splice status` names them on its accounts lines.
private const val FIVE_HOUR_MARK = "5h"
private const val SEVEN_DAY_MARK = "7d"
