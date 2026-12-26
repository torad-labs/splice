// NEW: 2026-09-23 (concentration) — the head's half of the TOML topology schema, moved out of Topology.kt
// unchanged when 5a4361dc4's roster rules took Topology.kt over the band-HIGH line on the layout tree.
// HeadConfig.provider is still a key into Topology.providers, the invariant ProviderConfig.catalogFor
// reads; only the file changed.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.model.ModelRates
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SystemPromptFileRead
import splice.core.prompt.SystemPromptMode
import splice.core.topology.catalog.FIRST_PUBLISHED_MODEL
import splice.core.util.TopologySlotsFailure
import java.nio.file.Path

/** What a route serves. [provider] is its topology key, not necessarily the key under which
 *  the route's credentials and books are stored. Only [HeadConfig] has a listener. */
public sealed class ServingSelection {
    public abstract val provider: String
    public abstract val discoveryPrefix: String
    public abstract val pinnedModel: String
    public abstract val modelSlots: Map<String, String>
    public abstract val contextWindow: Long?
    public abstract val systemPrompt: String?
    public abstract val systemPromptFile: String?
    public abstract val systemPromptMode: SystemPromptMode?
    public abstract val systemPromptStrip: String?
    public abstract val systemPromptStripFile: String?
    public abstract val models: List<HeadModel>?
    public abstract val rates: Map<String, ModelRates>?
    public abstract val picker: Boolean?
    public abstract val claude: ClaudeWrapperConfig

    /** The provider's whole roster. Only a configured head can narrow it or supply a separate
     *  rate card, picker preference or wrapper. */
    public data class Gateway(
        override val provider: String,
        private val config: ProviderConfig,
        override val discoveryPrefix: String,
        override val pinnedModel: String,
        override val contextWindow: Long? = config.contextWindow,
    ) : ServingSelection() {
        override val modelSlots: Map<String, String> get() = config.modelSlots
        override val systemPrompt: String? get() = config.systemPrompt
        override val systemPromptFile: String? get() = config.systemPromptFile
        override val systemPromptMode: SystemPromptMode? get() = config.systemPromptMode
        override val systemPromptStrip: String? get() = config.systemPromptStrip
        override val systemPromptStripFile: String? get() = config.systemPromptStripFile
        override val models: List<HeadModel>? = null
        override val rates: Map<String, ModelRates>? = null
        override val picker: Boolean? = null
        override val claude: ClaudeWrapperConfig = ClaudeWrapperConfig()
    }

    /** Boot pins and live window edits must not replace the selectors used on the next roster join. */
    public fun resolved(
        pinnedModel: String = this.pinnedModel,
        contextWindow: Long? = this.contextWindow,
    ): ServingSelection = when (this) {
        is Gateway -> copy(pinnedModel = pinnedModel, contextWindow = contextWindow)
        is HeadConfig -> copy(pinnedModel = pinnedModel, contextWindow = contextWindow)
    }

    public fun listsEvery(provider: ProviderConfig): Boolean = (picker ?: provider.picker) == true

    public val selectsFirstModel: Boolean
        get() = pinnedModel == FIRST_PUBLISHED_MODEL || FIRST_PUBLISHED_MODEL in modelSlots.values

    /** Several tiers may name one model. Legacy heads can also put a slot on a model row. */
    public fun tierModels(): Map<String, String> = if (modelSlots.isNotEmpty()) {
        modelSlots.entries.associate { (slot, id) -> slot.trim('"', '\'').lowercase() to id }
    } else {
        models.orEmpty().mapNotNull { model -> model.slot?.let { it.lowercase() to model.id } }.toMap()
    }

    private val hasPrompt: Boolean get() = systemPrompt != null || systemPromptFile != null

    /** An explicitly empty prompt opts out of the shipped instructions. Preserve the source names
     *  in prompt records, including those shared by a head and its provider. */
    public fun systemPromptFor(
        key: String,
        configDir: Path,
        shipped: String? = null,
        readFile: SystemPromptFileRead = SystemPromptFileRead {
            throw IllegalStateException("a prompt file reader is required")
        },
    ): HeadSystemPrompt =
        if (shipped != null && !hasPrompt) {
            HeadSystemPrompt(text = shipped, configDir = configDir, source = "splice:$key")
        } else {
            HeadSystemPrompt(
                text = systemPrompt,
                file = systemPromptFile,
                mode = systemPromptMode ?: SystemPromptMode.APPEND,
                configDir = configDir,
                readFile = readFile,
                source = "head:$key",
            )
        }

    /** The strip layer `system_prompt_strip` or `system_prompt_strip_file` names, which rides IN FRONT of
     *  [systemPromptFor]'s layer whatever that layer is: the shipped prompt, the operator's own append, a replace or
     *  none. It is how one table both deletes paragraphs from the client's field and adds its own text, which a
     *  single `system_prompt_mode` cannot say. Null when neither key is set; both set, an unreadable file or a
     *  pattern list with no pattern is a load error (HeadSystemPrompt). */
    public fun systemPromptStripFor(
        key: String,
        configDir: Path,
        readFile: SystemPromptFileRead = SystemPromptFileRead {
            throw IllegalStateException("a prompt file reader is required")
        },
    ): HeadSystemPrompt? =
        if (systemPromptStrip == null && systemPromptStripFile == null) {
            null
        } else {
            HeadSystemPrompt(
                text = systemPromptStrip,
                file = systemPromptStripFile,
                mode = SystemPromptMode.STRIP,
                configDir = configDir,
                readFile = readFile,
                source = "head:$key",
            )
        }
}

@Serializable
public data class HeadModel(
    val id: String,
    val slot: String? = null,
)

@Serializable
public data class HeadConfig(
    override val provider: String,
    val port: Int,
    @SerialName("discovery_prefix") override val discoveryPrefix: String,
    /** Required on every head except one whose provider forwards the client's own Claude login, where
     *  the client picks its models; a pin there selects only the launch default, never the roster.
     *  `@first` selects the first currently published model that this head may serve. */
    @SerialName("pinned_model") override val pinnedModel: String = "",
    override val models: List<HeadModel>? = null,
    /** Tier mappings without a serving allowlist. [models] still restricts the roster; its entries
     *  must not carry slots alongside this map. Keys are tiers, values are model ids, and one id may
     *  fill several tiers (2026-10-15: claudex runs opus and sonnet on one gpt-6.1-sol). */
    @SerialName("model_slots") override val modelSlots: Map<String, String> = emptyMap(),
    @SerialName("context_window") override val contextWindow: Long? = null,
    val overrides: Map<String, String> = emptyMap(),
    override val claude: ClaudeWrapperConfig = ClaudeWrapperConfig(),
    /** V4-36: standing instructions this head places on EVERY turn. Inline text or
     *  [systemPromptFile] — never both (the resolver makes that a config error at load) — and
     *  [systemPromptMode] picks the seam: `append` (the default) adds the text beside Claude
     *  Code's own system field, `replace` SUBSTITUTES it, which strips the harness instructions
     *  Claude Code ships in that field. Absent takes what splice ships for the head's provider, appended (the
     *  OpenAI Responses adapter ships one, 2026-10-28; every other dialect ships none, so its bytes are
     *  unchanged). Empty is no standing prompt at all, the way to turn a shipped one off. */
    @SerialName("system_prompt") override val systemPrompt: String? = null,
    @SerialName("system_prompt_file") override val systemPromptFile: String? = null,
    @SerialName("system_prompt_mode") override val systemPromptMode: SystemPromptMode? = null,
    /** A strip pattern list (inline, or a file, never both) applied before [systemPrompt]'s layer, so a head can
     *  delete paragraphs from the client's field AND keep an append (its own or the shipped one). See
     *  [systemPromptStripFor]. Absent takes the provider's. */
    @SerialName("system_prompt_strip") override val systemPromptStrip: String? = null,
    @SerialName("system_prompt_strip_file") override val systemPromptStripFile: String? = null,
    /** V4-37: this head's OWN rate card, keyed by model id, USD per million tokens — an account
     *  tier or a reseller markup that differs from the provider's published card. It WINS over the
     *  provider model entry for the ids it names; an id it does not name keeps the provider's rates,
     *  and with neither declared the statusline falls back to the client's own `total_cost_usd`
     *  exactly as it does today. The case this exists for is two heads on ONE provider billed
     *  differently — every other head is already correct from the provider entry alone.
     *
     *  It is folded into the catalog by [catalogFor] rather than threaded separately, because the
     *  catalog is what the statusline already receives: the head's card then reaches the cost
     *  segment without a new field on the runtime head handle or a second wiring path. */
    override val rates: Map<String, ModelRates>? = null,
    /** custom-provider (issue #680): whether this head is in the door's /model. Wins over its provider's `picker`;
     *  absent on both = the door's own rule. */
    override val picker: Boolean? = null,
) : ServingSelection() {
    init {
        val slots = modelSlots.keys.map { it.trim('"', '\'').lowercase() }
        if (slots.any { it !in headModelSlots }) throw TopologySlotsFailure(TopologySlotsFailure.Problem.UNKNOWN)
        if (slots.distinct().size != slots.size) throw TopologySlotsFailure(TopologySlotsFailure.Problem.DUPLICATE)
        if (modelSlots.values.any(String::isBlank)) throw TopologySlotsFailure(TopologySlotsFailure.Problem.BLANK_ID)
        if (modelSlots.isNotEmpty() && models.orEmpty().any { it.slot != null }) {
            throw TopologySlotsFailure(TopologySlotsFailure.Problem.COMPETING)
        }
    }

    /** This head as it is served, with what its [provider] says where the head says nothing: the window, the tiers'
     *  models and the standing prompt (the same values the gateway serves the provider with), so a value written once
     *  on the provider serves the head too and one the head states wins. A head that names its tiers on its models
     *  carries its own. The strip pair is inherited the same way, as one value. */
    public fun servedOn(provider: ProviderConfig): HeadConfig {
        val ownTiers = modelSlots.isNotEmpty() || models.orEmpty().any { it.slot != null }
        val ownPrompt = systemPrompt != null || systemPromptFile != null
        return copy(
            contextWindow = contextWindow ?: provider.contextWindow,
            modelSlots = if (ownTiers) modelSlots else provider.modelSlots,
            systemPrompt = if (ownPrompt) systemPrompt else provider.systemPrompt,
            systemPromptFile = if (ownPrompt) systemPromptFile else provider.systemPromptFile,
            systemPromptMode = systemPromptMode ?: provider.systemPromptMode,
        ).withStripOf(provider)
    }

    /** The strip pair as one value: the head's own when it sets either key, else its provider's. */
    private fun withStripOf(provider: ProviderConfig): HeadConfig =
        if (systemPromptStrip != null || systemPromptStripFile != null) {
            this
        } else {
            copy(systemPromptStrip = provider.systemPromptStrip, systemPromptStripFile = provider.systemPromptStripFile)
        }
}
