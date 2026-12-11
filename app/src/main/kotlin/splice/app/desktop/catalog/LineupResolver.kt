package splice.app.desktop.catalog

import splice.app.provider.ServedProvider
import splice.client.desktop.GatewayDiscovery
import splice.client.models.AnthropicTiers
import splice.core.model.ModelTierSuffix

/** Resolves any selector, alias, `[1m]` variant, readable name, or raw backend id against a [DesktopLineup]. */
internal class LineupResolver(private val lineup: DesktopLineup) {
    private val discovery = GatewayDiscovery()
    private val tiers = AnthropicTiers()

    fun canonicalOf(provider: ServedProvider, upstream: String): String {
        val base = ModelTierSuffix.strip(upstream)
        return tiers.modelOf(base) ?: provider.catalog.live().names.nameOf(base)
    }

    fun canonicalId(selector: String): String {
        val hit = findAny(selector) ?: findDesktopOnly(selector) ?: return selector
        return canonicalOf(hit.first, hit.second.upstream)
    }

    fun findAny(selector: String): Pair<ServedProvider, DoorModel>? = find(selector) ?: findClaude(selector)

    fun find(selector: String): Pair<ServedProvider, DoorModel>? =
        findDirect(selector)
            ?: ModelTierSuffix.strip(selector).takeIf { it != selector }?.let(::findDirect)
            ?: findByRawUpstream(ModelTierSuffix.strip(selector))

    fun findDesktopOnly(selector: String): Pair<ServedProvider, DoorModel>? =
        findDesktopOnlyDirect(selector)
            ?: ModelTierSuffix.strip(selector).takeIf { it != selector }?.let(::findDesktopOnlyDirect)
            ?: findDesktopOnlyByUpstream(ModelTierSuffix.strip(selector))

    private fun findDirect(selector: String): Pair<ServedProvider, DoorModel>? {
        val model = matchRow(lineup.models, selector)
            ?: return standingFor(selector)?.takeIf { it != selector }?.let(::findDirect)
        return lineup.providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun matchRow(rows: List<DoorModel>, selector: String): DoorModel? =
        rows.firstOrNull { it.model == selector }
            ?: rows.firstOrNull { ModelTierSuffix.strip(it.model) == selector }
            ?: discovery.selectorOf(selector)?.let { listed ->
                rows.firstOrNull { it.model == listed || ModelTierSuffix.strip(it.model) == listed }
            }
            ?: findByAlias(rows, selector)

    private fun findByAlias(rows: List<DoorModel>, selector: String): DoorModel? {
        val aliased = lineup.aliases.of(selector) ?: return null
        val stripped = ModelTierSuffix.strip(aliased.model)
        return rows.firstOrNull { it.provider == aliased.provider && it.upstream == aliased.model }
            ?: rows.firstOrNull { it.provider == aliased.provider && ModelTierSuffix.strip(it.upstream) == stripped }
    }

    private fun findByRawUpstream(stripped: String): Pair<ServedProvider, DoorModel>? {
        if (tiers.tierOf(stripped) != null) return null
        val model = lineup.picker.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped }
            ?: lineup.models.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped }
            ?: return null
        return lineup.providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun findClaude(selector: String): Pair<ServedProvider, DoorModel>? {
        val native = tiers.modelOf(ModelTierSuffix.strip(selector)) ?: return null
        val model = lineup.picker.firstOrNull { tiers.modelOf(ModelTierSuffix.strip(it.upstream)) == native }
            ?: lineup.models.firstOrNull { tiers.modelOf(ModelTierSuffix.strip(it.upstream)) == native }
            ?: return null
        return lineup.providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun standingFor(selector: String): String? = lineup.aliases.canonical(selector).takeIf { it != selector }
        ?: lineup.providers.firstNotNullOfOrNull { it.catalog.live().names.selectorOf(selector) }

    private fun findDesktopOnlyDirect(selector: String): Pair<ServedProvider, DoorModel>? {
        val model = matchRow(lineup.desktopModels, selector)
            ?: return desktopStandingFor(selector)?.takeIf { it != selector }?.let(::findDesktopOnlyDirect)
        return lineup.desktopOnly.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun desktopStandingFor(selector: String): String? =
        lineup.desktopOnly.firstNotNullOfOrNull { it.catalog.live().names.selectorOf(selector) }

    private fun findDesktopOnlyByUpstream(stripped: String): Pair<ServedProvider, DoorModel>? {
        val model = lineup.desktopModels.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped } ?: return null
        return lineup.desktopOnly.firstOrNull { it.key == model.provider }?.let { it to model }
    }
}
