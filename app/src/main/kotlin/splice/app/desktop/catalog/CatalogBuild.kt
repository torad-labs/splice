// NEW: 2026-11-20 — the model catalog (ProviderCatalog) built from what the signed-in, configured providers publish.
// This is the producer: it knows nothing of Desktop, the door or any other consumer, only how to turn one provider's
// live ModelCatalog into the catalog's facts. Which heads are signed in and configured, and which of several heads on
// one provider to read, is the caller's decision (CatalogSource per provider); this never asks a socket or an auth
// store itself.
package splice.app.desktop.catalog

import splice.client.models.AnthropicTiers
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelListing
import splice.core.model.ModelServeWindows
import splice.core.topology.ChatEffortVocabularyConfig
import splice.provider.antigravity.ANTIGRAVITY_KEY

/** One signed-in, configured provider's live catalog, as the caller reads it: [provider] is the key splice.toml (or
 *  the provider's own name) gives it, [catalog] the model catalog of the head the caller chose to read it from,
 *  [effortVocabulary] the effort vocabulary the provider declares, which names the levels its models take when their
 *  endpoint names none of its own, and [reasoningEffort] the provider's explicit `quirks.reasoning_effort` flag,
 *  where only `false` takes a model's levels away. */
internal data class CatalogSource(
    val provider: String,
    val catalog: ModelCatalog,
    val effortVocabulary: ChatEffortVocabularyConfig? = null,
    val reasoningEffort: Boolean? = null,
)

internal class CatalogBuild {
    private val reasoning = CatalogReasoning()

    /** The catalog of [signedIn]'s providers: every model each one's catalog carries now, each with the facts its
     *  provider's own list published for it. A model two providers serve is listed under each; a model one provider
     *  serves under two rows (a declared row and its `[1m]` variant) is listed once, on the first. */
    fun of(signedIn: List<CatalogSource>): ProviderCatalog {
        val models = signedIn.flatMap { source ->
            val live = source.catalog.live()
            live.models.map { entry -> model(source, live, entry) }
        }.distinctBy { it.provider to it.id }
        return ProviderCatalog(models)
    }

    private fun model(source: CatalogSource, catalog: ModelCatalog, entry: ModelEntry): CatalogModel {
        val id = catalog.stripSuffixes(entry.id)
        val listing = entry.listed?.listing ?: ModelListing()
        val known = KnownModelMetadata.find(catalog.vendorBaseUrl, id)
            ?: KnownModelMetadata.findByProvider(source.provider, id)
        val label = label(id, entry, known)
        val contextWindow = ModelServeWindows.forRow(catalog, entry.id)
        val resolved = reasoning.resolve(source, id, listing, known)
        val description = listing.description.ifBlank { entry.description }
            .ifBlank { known?.description.orEmpty() }
            .ifBlank { fallbackDescription(source.provider, contextWindow, resolved.levels) }
        return CatalogModel(
            provider = source.provider,
            id = id,
            label = label,
            description = description,
            reasoningLevels = resolved.levels,
            defaultReasoningLevel = resolved.defaultLevel,
            reasons = resolved.reasons,
            contextWindow = contextWindow,
            source = listing.source,
        )
    }

    private fun fallbackDescription(provider: String, contextWindow: Long, levels: List<String>): String {
        if (!provider.equals(ANTIGRAVITY_KEY, ignoreCase = true)) return ""
        val window = when {
            contextWindow >= ONE_MILLION_WINDOW -> "1M context window"
            contextWindow >= ONE_THOUSAND_WINDOW -> "${contextWindow / ONE_THOUSAND_WINDOW}K context window"
            else -> null
        }
        val effort = "adjustable reasoning effort".takeIf { levels.isNotEmpty() }
        val traits = listOfNotNull(window, effort).joinToString(" and ")
        return if (traits.isEmpty()) "Antigravity model." else "Antigravity model with $traits."
    }

    private fun label(id: String, entry: ModelEntry, known: KnownModel?): String {
        val published = entry.listed?.label?.takeIf(String::isNotBlank)
        val declared = entry.label.takeIf(String::isNotBlank)
        return published?.takeUnless { rawName(it, id) }
            ?: declared?.takeUnless { rawName(it, id) }
            ?: known?.label?.takeIf(String::isNotBlank)
            ?: readable(id, published ?: declared)
    }

    private fun readable(id: String, selected: String?): String {
        val file = filename(id)
        if (!isModelFile(file)) return selected?.takeIf { it != id } ?: words(file)
        val stem = file.replace(MODEL_EXTENSION, "").replace(QUANTIZATION_SUFFIX, "").replace(REVISION_SUFFIX, "")
        return words(stem.ifBlank { file })
    }

    private fun words(name: String): String = name.split('-', '_').joinToString(" ") { word ->
        word.replaceFirstChar { it.titlecase() }
    }

    private fun rawName(name: String, id: String): Boolean =
        name.equals(id, ignoreCase = true) || name.equals(filename(id), ignoreCase = true) || isModelFile(name)

    private fun filename(id: String): String = id.substringAfterLast('/').substringAfterLast('\\')

    private fun isModelFile(name: String): Boolean =
        MODEL_EXTENSION.containsMatchIn(name) || QUANTIZATION_SUFFIX.containsMatchIn(name)
}

private val MODEL_EXTENSION = Regex("(?i)\\.(?:gguf|safetensors|onnx|pth|pt|bin)$")
private val QUANTIZATION_SUFFIX = Regex("(?i)[-_](?:iq[1-8]|q[1-8])[_-][a-z0-9_-]+$")
private val REVISION_SUFFIX = Regex("(?i)[-_](?=[0-9a-f]{8,16}$)(?=[0-9a-f]*[a-f])[0-9a-f]{8,16}$")

/** The effort rungs in ascending order, for a declared vocabulary's words, which arrive keyed by client level and so
 *  in no order of their own. A word the ladder doesn't rank keeps its first-seen place after the ranked ones. */
private val EFFORT_LADDER = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

/** The effort rungs of a model nothing names levels for: the three every wire dialect sends an effort as (the chat
 *  dialect's budget tiers, ChatEffortTiers), so each one a picker offers reaches the provider as asked. */
private val DEFAULT_REASONING_LEVELS = listOf("low", "medium", "high")
private const val DEFAULT_REASONING_LEVEL = "high"

private data class ResolvedReasoning(val levels: List<String>, val defaultLevel: String?, val reasons: Boolean)

private class CatalogReasoning {
    private val tiers = AnthropicTiers()

    /** [id]'s reasoning levels, from the first that names any: its provider's list, the provider's declared
     *  vocabulary, the known-model table, else low, medium and high. Every model has levels, whatever its list says
     *  or leaves out, but one on a provider the person set `quirks.reasoning_effort = false` for, whose requests
     *  carry no effort.
     *  Until Dec 9, 2026 the last step asked for `reasoning_effort = true` or a list that said the model reasons,
     *  and a list that said it did not was believed, so a model on a provider with a plain model list, or one only
     *  splice.toml declares, had no effort control in Claude Desktop, while every turn it ran was already sent an
     *  effort (the wire sends one unless the quirk is false). */
    fun resolve(source: CatalogSource, id: String, listing: ModelListing, known: KnownModel?): ResolvedReasoning {
        if (source.reasoningEffort == false) return ResolvedReasoning(emptyList(), null, reasons = false)
        val declared = source.effortVocabulary?.takeIf { declaredMatches(it, id) }
        // One of Claude's own models keeps what its list says: Claude Code and Desktop hold its ladder themselves.
        val presumed = source.reasoningEffort == true || listing.reasons || tiers.modelOf(id) == null
        val fallbackLevels = DEFAULT_REASONING_LEVELS.takeIf { presumed }.orEmpty()
        val levels = listing.efforts
            .ifEmpty { declared?.let { declaredLevels(it, id) }.orEmpty() }
            .ifEmpty { known?.reasoningLevels.orEmpty() }
            .ifEmpty { fallbackLevels }
        val defaultLevel = defaultLevel(listing, declared, known, levels, levels === fallbackLevels)
        return ResolvedReasoning(levels, defaultLevel, reasons = listing.reasons || levels.isNotEmpty())
    }

    private fun defaultLevel(
        listing: ModelListing,
        declared: ChatEffortVocabularyConfig?,
        known: KnownModel?,
        levels: List<String>,
        usedFallback: Boolean,
    ): String? = listing.defaultEffort
        ?: declared?.default?.takeIf { it in levels }
        ?: known?.defaultEffort?.takeIf { it in levels }
        ?: DEFAULT_REASONING_LEVEL.takeIf { usedFallback && it in levels }

    /** Whether a provider-declared vocabulary speaks for [id]: the same model scope the wire honours
     *  ([ChatEffortVocabulary.effort] — a pattern the id misses keeps the legacy budget tiers), and null is every id. */
    private fun declaredMatches(vocabulary: ChatEffortVocabularyConfig, id: String): Boolean =
        vocabulary.modelPattern?.let(::Regex)?.containsMatchIn(id) != false

    /** The levels a provider-declared vocabulary names for [id]: the distinct words it maps to, which are what the
     *  wire sends the model, in the effort ladder's order (a word the ladder doesn't rank keeps its place, last). */
    private fun declaredLevels(vocabulary: ChatEffortVocabularyConfig, id: String): List<String> {
        if (!declaredMatches(vocabulary, id)) return emptyList()
        return vocabulary.normalizedLevels().values.distinct()
            .sortedBy { EFFORT_LADDER.indexOf(it).takeIf { rank -> rank >= 0 } ?: EFFORT_LADDER.size }
    }
}

// Context window threshold for formatting 1M windows in fallback Antigravity descriptions.
private const val ONE_MILLION_WINDOW: Long = 1_000_000L

// Context window divisor for formatting K-token windows in fallback Antigravity descriptions.
private const val ONE_THOUSAND_WINDOW: Long = 1_000L
