// NEW: v0.4.0 FEATURES.md §1 — the profiles `splice add` knows — one per auth-kind/dialect pair
// Topology already validates — as DATA: the wire shape, the default provider key, the starter models.
// The command asks the operator only for what a profile cannot know (a base URL for a generic
// OpenAI-compatible endpoint, models where the profile ships none), and this class renders the provider
// table that is APPENDED to the operator's file, never merged into it. Nov 30, 2026 (0.7.0): heads are not
// supported, so an add writes the provider alone and the gateway serves it in `claude`'s /model.
package splice.onboarding

import splice.core.model.ModelRates

// V4-35: the content blocks DeepSeek's Anthropic-compatibility table marks Supported.
// Everything absent here — redacted_thinking, image, document, search_result, mcp_tool_use,
// mcp_tool_result, container_upload, code_execution_tool_result — they reject.
// ORACLE 2026-09-16: NOT a reading of DeepSeek's compatibility table — the table says what is
// SUPPORTED, which is a different claim from what is REJECTED, and reading the first as the second
// is how image and document spent a campaign being dropped. This is the endpoint's own accepted set,
// read out of its deserializer by POSTing an unknown variant: it answers `unknown variant X,
// expected one of ...` and names all nine. Re-probe rather than edit from docs.

/** In a profile's extra provider lines, where the provider's key goes: a second provider from the same profile is
 *  named by the operator, so a table header cannot spell the catalogue's own key. */
internal const val KEY_SLOT = "{key}"

/** One model row; [slots] are the Claude model slots a passthrough head maps it to (fable/opus/...). */
internal data class AddModel(
    val id: String,
    val label: String,
    val contextWindow: Long,
    val slots: List<String> = emptyList(),
    /** V4-37: this row's rate card, USD per million tokens, so a freshly added head prices its own
     *  spend instead of the client's Anthropic-priced figure. Null = no card, and the statusline
     *  renders the client's number exactly as it did before. */
    val rates: ModelRates? = null,
    /** V4-232: the Claude model the client resolves this row as (ModelEntry.clientModel). Null = none. */
    val clientModel: String? = null,
    /** False when the operator omitted `:window` (or `context_window` in JSON) so the endpoint's served window
     *  should be adopted when smaller than [DEFAULT_WINDOW]. */
    val windowDeclared: Boolean = true,
) {
    /** The rate card emitted INLINE on the model row — never as a `[providers.X.models.rates]`
     *  sub-table. That spelling repeats its header once per model, and splice's own
     *  TomlStructurePreflight.rejectDuplicateModelKeys refuses a repeated single-bracket header
     *  ("defined twice ... ktoml silently merges both bodies"), so it is a hard parse error for any
     *  provider with more than one model. Inline is the only form that survives. */
    internal fun ratesLine(): List<String> = rates?.let { r ->
        val write = r.cacheWrite?.let { w -> ", cache_write = $w" }.orEmpty() +
            r.cacheWriteHourly?.let { w -> ", cache_write_1h = $w" }.orEmpty()
        // V4-240: the long-context tier rides FLAT on the same inline card, `long_context_` keys, for
        // the reason above and because ktoml cannot read a table nested in it (ModelRatesToml).
        val tier = r.longContext?.let { t ->
            val tierWrite = t.cacheWrite?.let { w -> ", long_context_cache_write = $w" }.orEmpty() +
                t.cacheWriteHourly?.let { w -> ", long_context_cache_write_1h = $w" }.orEmpty()
            ", long_context_over_input_tokens = ${t.overInputTokens}, long_context_input = ${t.input}, " +
                "long_context_cache_read = ${t.cacheRead}, long_context_output = ${t.output}$tierWrite"
        }.orEmpty()
        listOf("rates = { input = ${r.input}, cache_read = ${r.cacheRead}, output = ${r.output}$write$tier }")
    } ?: emptyList()
}

/** One profile. What `splice setup` reads to tick a head — [name], [AddHeadSpec.key], [AddProviderSpec.authKind] —
 *  is public (LAYOUT-01); the rest is this verb's, and only this module constructs one. */
@ConsistentCopyVisibility
public data class AddProfile internal constructor(
    public val name: String,
    /** Null when the operator must supply it (`--base-url`). */
    internal val baseUrl: String?,
    public val provider: AddProviderSpec,
    public val head: AddHeadSpec,
    internal val labels: AddLabels,
    internal val models: List<AddModel>,
    internal val policy: AddModelPolicy = AddModelPolicy(),
) {
    /** What added the row, named in its TOML comment and the verb's title. */
    internal val origin: String get() = "splice add $name"

    /** What the profile is, in a line: the plan or service and how it signs in. The setup tick list says it beside
     *  the profile's name, which alone ("codex", "muse") does not say what plan it is. */
    public val summary: String get() = labels.summary

    /** True when the client picks among its own models on this profile, so there is none to choose at setup. */
    public val ownModels: Boolean get() = policy.clientRoster

    /** The models this profile writes by default, as a picker offers them (setup, spec section 1). None where the
     *  client shows its own. */
    public val modelChoices: List<AddModelChoice>
        get() = if (ownModels) emptyList() else models.map { AddModelChoice(it.id, it.label, it.contextWindow) }
}

/** One of a profile's own models: its id, its name and the context window it is written with. */
public data class AddModelChoice(val id: String, val label: String, val contextWindow: Long)

/** The provider table a profile renders: the wire [dialect] it speaks, the [authKind] that signs it in, whether the
 *  operator must supply a key, and any [extra] provider lines. Only this module constructs one. */
@ConsistentCopyVisibility
public data class AddProviderSpec internal constructor(
    internal val dialect: String,
    public val authKind: String,
    /** Whether an API-key profile needs a key from the operator. Local runtimes use a non-secret
     *  placeholder at save instead; OAuth and client profiles have their own sign-in path. */
    internal val requiresKey: Boolean = authKind == API_KEY,
    /** Extra provider lines, already valid TOML (a default vendor header, for one). */
    internal val extra: List<String> = emptyList(),
)

/** The [key] a profile's provider is written under. Only this module constructs one. */
@ConsistentCopyVisibility
public data class AddHeadSpec internal constructor(
    /** Default provider key; empty when the operator must name it (`--name`). */
    public val key: String,
)

/** How a profile describes itself: the [summary] line the wizard lists. */
internal data class AddLabels(
    val summary: String,
)

/** How the endpoint's model list is used for a profile. */
internal data class AddModelPolicy(
    /** Whether the endpoint's model list decides the models check. False for a server that answers
     *  ANY model id (llama-server lists a file path, not the id a row sends): there an unlisted row
     *  is trusted and reported as such, the rule LocalRuntimeProbe applies at boot. */
    val listAuthoritative: Boolean = true,
    /** The client shows its own models and picks among them, as Claude Code does on its own login: the head names
     *  no launch default and no roster, so a model the vendor ships tomorrow is there without a line changing. */
    val clientRoster: Boolean = false,
    /** Built-in cloud providers discover their models live from their API rather than hardcoding rows in splice.toml.
     *  Only custom inference endpoints and local runtimes prompt for or require manually declared models. */
    val discoverModels: Boolean = false,
)

public class AddProfiles {

    private val profiles = AddProfileCatalog().rows

    /** The profile named [name]. */
    public fun find(name: String): AddProfile? = profiles.firstOrNull { profile -> profile.name == name }

    internal fun describe(): List<String> = profiles.map { "${it.name.padEnd(NAME_PAD)} ${it.labels.summary}" }

    /** Every profile `splice add` knows. The wizard ticks from this list, never a typed roster. */
    public fun catalog(): List<AddProfile> = profiles

    /** The env var an api-key provider reads: the key upper-cased with dashes as underscores. */
    public fun apiKeyEnv(key: String): String = key.uppercase().replace('-', '_') + "_API_KEY"

    /** The provider table for [key], appended verbatim; every value quoted. [profile] is the RESOLVED one: base URL and
     *  models already filled in by the command. [family] is the family a second provider at another's address keeps
     *  (a second API key on OpenRouter), so Accounts lists it beside the first. */
    internal fun toml(profile: AddProfile, key: String, family: String? = null): String {
        val origin = listOf("", "# Added by `${profile.origin}`.")
        return (origin + providerTable(profile, key, family)).joinToString("\n") + "\n"
    }

    /** [profile]'s model rows alone, appended to the provider [key] the file already holds. */
    internal fun modelsToml(profile: AddProfile, key: String): String =
        (listOf("", "# Added by `${profile.origin}`.") + modelTables(profile.models, key)).joinToString("\n") + "\n"

    /** The model windows and tier bindings belong to the provider. */
    private fun providerTable(profile: AddProfile, key: String, family: String?): List<String> {
        val authKind = profile.provider.authKind
        val auth = if (authKind == API_KEY) {
            """auth = { kind = "api-key", env = "${apiKeyEnv(key)}" }"""
        } else {
            """auth = { kind = "$authKind" }"""
        }
        val extras = profile.provider.extra.map { it.replace(KEY_SLOT, key) }
        val (mergedExtras, trailingFamily) = mergeFamily(extras, key, family)
        return listOfNotNull(
            "[providers.$key]",
            "dialect = \"${profile.provider.dialect}\"",
            "base_url = \"${profile.baseUrl.orEmpty()}\"",
            auth,
            profile.models.firstOrNull()?.id
                ?.takeUnless { profile.policy.clientRoster }
                ?.let { "pinned_model = \"$it\"" },
            tierLine(profile),
        ) + mergedExtras + modelTables(profile.models, key) + trailingFamily
    }

    private fun mergeFamily(extras: List<String>, key: String, family: String?): Pair<List<String>, List<String>> {
        if (family == null) return extras to emptyList()
        val inlineIdx = extras.indexOfFirst { line ->
            val code = line.substringBefore('#').trim()
            code.startsWith("discovery = {") && code.endsWith("}")
        }
        if (inlineIdx < 0) return extras to listOf("[providers.$key.discovery]", "family = \"$family\"")
        val raw = extras[inlineIdx]
        val comment = if ('#' in raw) " #" + raw.substringAfter('#') else ""
        val inner = raw.substringBefore('#').trim().removePrefix("discovery = {").removeSuffix("}").trim().trimEnd(',')
        val body = if (inner.isEmpty()) "family = \"$family\"" else "$inner, family = \"$family\""
        val merged = "discovery = { $body }$comment"
        return extras.mapIndexed { idx, s -> if (idx == inlineIdx) merged else s } to emptyList()
    }

    private fun tierLine(profile: AddProfile): String? {
        if (profile.policy.clientRoster) return null
        val tiers = profile.models.flatMap { model -> model.slots.map { "$it = \"${model.id}\"" } }
        return tiers.takeIf { it.isNotEmpty() }?.joinToString(prefix = "model_slots = { ", postfix = " }")
    }

    private fun modelTables(models: List<AddModel>, key: String): List<String> = models.flatMap { model ->
        listOfNotNull(
            "[[providers.$key.models]]",
            "id = \"${model.id}\"",
            "label = \"${model.label}\"",
            "context_window = ${model.contextWindow}",
            model.clientModel?.let { "client_model = \"$it\"" },
        ) + model.ratesLine()
    }
}

private const val NAME_PAD = 12
