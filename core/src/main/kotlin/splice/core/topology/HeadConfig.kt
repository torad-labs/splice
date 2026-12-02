// NEW: 2026-09-23 (concentration) — the head's half of the TOML topology schema, moved out of Topology.kt
// unchanged when 5a4361dc4's roster rules took Topology.kt over the band-HIGH line on the layout tree.
// HeadConfig.provider is still a key into Topology.providers, the invariant ProviderConfig.catalogFor
// reads; only the file changed.
package splice.core.topology

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import splice.core.model.ModelRates
import splice.core.prompt.HeadSystemPrompt
import splice.core.prompt.SystemPromptMode
import splice.core.topology.catalog.FIRST_PUBLISHED_MODEL
import splice.core.util.TopologySlotsFailure
import java.nio.file.Path

@Serializable
public data class HeadModel(
    val id: String,
    val slot: String? = null,
)

@Serializable
public data class HeadConfig(
    val provider: String,
    val port: Int,
    @SerialName("discovery_prefix") val discoveryPrefix: String,
    /** Required on every head except one whose provider forwards the client's own Claude login, where
     *  the client picks its models; a pin there selects only the launch default, never the roster.
     *  `@first` selects the first currently published model that this head may serve. */
    @SerialName("pinned_model") val pinnedModel: String = "",
    val models: List<HeadModel>? = null,
    /** Tier mappings without a serving allowlist. [models] still restricts the roster; its entries
     *  must not carry slots alongside this map. Keys are tiers, values are model ids, and one id may
     *  fill several tiers (2026-10-15: claudex runs opus and sonnet on one gpt-6.1-sol). */
    @SerialName("model_slots") val modelSlots: Map<String, String> = emptyMap(),
    @SerialName("context_window") val contextWindow: Long? = null,
    val overrides: Map<String, String> = emptyMap(),
    val claude: ClaudeWrapperConfig = ClaudeWrapperConfig(),
    /** V4-36: standing instructions this head places on EVERY turn. Inline text or
     *  [systemPromptFile] — never both (the resolver makes that a config error at load) — and
     *  [systemPromptMode] picks the seam: `append` (the default) adds the text beside Claude
     *  Code's own system field, `replace` SUBSTITUTES it, which strips the harness instructions
     *  Claude Code ships in that field. Absent takes what splice ships for the head's provider, appended (the
     *  OpenAI Responses adapter ships one, 2026-10-28; every other dialect ships none, so its bytes are
     *  unchanged). Empty is no standing prompt at all, the way to turn a shipped one off. */
    @SerialName("system_prompt") val systemPrompt: String? = null,
    @SerialName("system_prompt_file") val systemPromptFile: String? = null,
    @SerialName("system_prompt_mode") val systemPromptMode: SystemPromptMode? = null,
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
    val rates: Map<String, ModelRates>? = null,
    /** custom-provider (issue #680): whether this head is in the door's /model. Wins over its provider's `picker`;
     *  absent on both = the door's own rule. */
    val picker: Boolean? = null,
    /** gateway-no-heads: this head is the stand-in a provider is built under when the gateway serves it with no head block
     *  (never read from splice.toml). A real head must name its pinned model and carry a picker model; the gateway's
     *  provider takes its pin from its own config, else its first row, and a roster that is empty boots and says so. */
    @Transient val servedByGateway: Boolean = false,
) {
    init {
        val slots = modelSlots.keys.map { it.trim('"', '\'').lowercase() }
        if (slots.any { it !in headModelSlots }) throw TopologySlotsFailure(TopologySlotsFailure.Problem.UNKNOWN)
        if (slots.distinct().size != slots.size) throw TopologySlotsFailure(TopologySlotsFailure.Problem.DUPLICATE)
        if (modelSlots.values.any(String::isBlank)) throw TopologySlotsFailure(TopologySlotsFailure.Problem.BLANK_ID)
        if (modelSlots.isNotEmpty() && models.orEmpty().any { it.slot != null }) {
            throw TopologySlotsFailure(TopologySlotsFailure.Problem.COMPETING)
        }
    }

    /** custom-provider (cp-picker): whether this head lists every model its endpoint lists beside the declared ones, by
     *  its own `picker = true`, else its [provider]'s. */
    public fun listsEvery(provider: ProviderConfig): Boolean = (picker ?: provider.picker) == true

    /** This head as it is served, with what its [provider] says where the head says nothing: the window, the tiers'
     *  models and the standing prompt (the same values the gateway serves the provider with), so a value written once
     *  on the provider serves the head too and one the head states wins. A head that names its tiers on its models
     *  carries its own. */
    public fun servedOn(provider: ProviderConfig): HeadConfig {
        val ownTiers = modelSlots.isNotEmpty() || models.orEmpty().any { it.slot != null }
        val ownPrompt = systemPrompt != null || systemPromptFile != null
        return copy(
            contextWindow = contextWindow ?: provider.contextWindow,
            modelSlots = if (ownTiers) modelSlots else provider.modelSlots,
            systemPrompt = if (ownPrompt) systemPrompt else provider.systemPrompt,
            systemPromptFile = if (ownPrompt) systemPromptFile else provider.systemPromptFile,
            systemPromptMode = systemPromptMode ?: provider.systemPromptMode,
        )
    }

    /** An explicit default or tier that must come from the provider's live list. */
    public val selectsFirstModel: Boolean
        get() = pinnedModel == FIRST_PUBLISHED_MODEL || FIRST_PUBLISHED_MODEL in modelSlots.values

    /** The declared tier-to-id map, independent of the provider's discovered roster.
     *  Several tiers may name one model; each keeps the same allowlisted client selector. */
    public fun tierModels(): Map<String, String> = if (modelSlots.isNotEmpty()) {
        modelSlots.entries.associate { (slot, id) -> slot.trim('"', '\'').lowercase() to id }
    } else {
        models.orEmpty().mapNotNull { model -> model.slot?.let { it.lowercase() to model.id } }.toMap()
    }

    /** V4-36: this head's standing prompt as its resolver. An ABSENT `system_prompt_mode` is the
     *  documented default rather than a missing value — an operator who names no mode gets
     *  `append` — so the default lives here, once, next to the schema that documents it, instead
     *  of being re-spelt at each wiring site. [key] names the head in the resolved source. [shipped] is
     *  the text splice ships for this head's provider: it rides, appended, only when the head sets
     *  neither `system_prompt` nor `system_prompt_file`. */
    public fun systemPromptFor(key: String, configDir: Path, shipped: String? = null): HeadSystemPrompt {
        val ownPrompt = systemPrompt != null || systemPromptFile != null
        return if (shipped != null && !ownPrompt) {
            HeadSystemPrompt(
                text = shipped,
                file = null,
                mode = SystemPromptMode.APPEND,
                configDir = configDir,
                source = "splice:$key",
            )
        } else {
            HeadSystemPrompt(
                text = systemPrompt,
                file = systemPromptFile,
                mode = systemPromptMode ?: SystemPromptMode.APPEND,
                configDir = configDir,
                source = "head:$key",
            )
        }
    }
}
