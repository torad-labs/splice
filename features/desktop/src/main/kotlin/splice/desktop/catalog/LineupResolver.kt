package splice.desktop.catalog

import splice.client.desktop.GatewayDiscovery
import splice.client.models.AnthropicTiers
import splice.core.model.ModelTierSuffix
import splice.desktop.DoorProvider

/** Resolves any selector, alias, `[1m]` variant, readable name, or raw backend id against a [DesktopLineup]. */
internal class LineupResolver(private val lineup: DesktopLineup) {
    private val discovery = GatewayDiscovery()
    private val tiers = AnthropicTiers()

    public fun canonicalOf(provider: DoorProvider, upstream: String): String {
        val base = ModelTierSuffix.strip(upstream)
        if (provider.joined) {
            lineup.models.firstOrNull { it.provider == provider.key && ModelTierSuffix.strip(it.upstream) == base }
                ?.listedAs?.let { return it }
        }
        return tiers.modelOf(base) ?: provider.catalog.live().names.nameOf(base)
    }

    public fun canonicalId(selector: String): String {
        val hit = lineup.findInDesktop(selector) ?: return selector
        return canonicalOf(hit.first, hit.second.upstream)
    }

    public fun findAny(selector: String): Pair<DoorProvider, DoorModel>? = find(selector) ?: findClaude(selector)

    public fun find(selector: String): Pair<DoorProvider, DoorModel>? =
        findDirect(selector, lineup.providers, lineup.models)
            ?: selector.takeUnless(::reserved)?.let { findByRawUpstream(ModelTierSuffix.strip(it)) }

    public fun findDesktopOnly(selector: String): Pair<DoorProvider, DoorModel>? =
        findDirect(selector, lineup.desktopOnly, lineup.desktopModels)
            ?: findDesktopOnlyByUpstream(ModelTierSuffix.strip(selector))

    private fun findDirect(
        selector: String,
        providers: List<DoorProvider>,
        rows: List<DoorModel>,
    ): Pair<DoorProvider, DoorModel>? {
        // A row's own selector outranks another provider's compatibility spelling, even with a window hint.
        val model = exact(rows, selector)
            ?: discovery.selectorOf(selector)?.let { exact(rows, it) }
            ?: byName(rows, providers, selector)
            ?: return null
        return providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun exact(rows: List<DoorModel>, selector: String): DoorModel? {
        val base = ModelTierSuffix.strip(selector)
        return rows.firstOrNull { it.model == selector }
            ?: rows.firstOrNull { it.model == base }
            ?: rows.firstOrNull { ModelTierSuffix.strip(it.model) == base }
    }

    private fun byName(rows: List<DoorModel>, providers: List<DoorProvider>, selector: String): DoorModel? {
        val alias = lineup.aliases.of(selector)
        val canonical = lineup.aliases.canonical(selector)
        val scope = if (canonical == selector) providers else providers.filter { it.key == alias?.provider }
        // A readable name remains reserved even while its owner is absent. Never retry it as a namesake's raw ID.
        readable(scope, selector)?.let { return byUpstream(rows, it) }
        return alias?.let { byUpstream(rows, it) }
            ?: canonical.takeIf { it != selector }?.let { readable(scope, it) }?.let { byUpstream(rows, it) }
    }

    // A selector a provider owns (under its prefix, or a readable name it published) stays that provider's while the
    // provider is away or no longer lists the model: another provider listing the same text as its own raw id (one
    // door passed through another) never takes it. A provider splice could not build is reserved by its prefix alone.
    private fun reserved(selector: String): Boolean =
        lineup.named(selector) != null ||
            readable(lineup.providers + lineup.leftOut.map(LeftOut::served), selector) != null

    private fun readable(providers: List<DoorProvider>, selector: String): AliasedSelector? =
        providers.firstNotNullOfOrNull { provider ->
            provider.catalog.names.upstreamOf(selector)?.let { AliasedSelector(provider.key, it) }
        }

    private fun byUpstream(rows: List<DoorModel>, aliased: AliasedSelector): DoorModel? {
        val stripped = ModelTierSuffix.strip(aliased.model)
        return rows.firstOrNull { it.provider == aliased.provider && it.upstream == aliased.model }
            ?: rows.firstOrNull { it.provider == aliased.provider && ModelTierSuffix.strip(it.upstream) == stripped }
    }

    private fun findByRawUpstream(stripped: String): Pair<DoorProvider, DoorModel>? {
        if (tiers.tierOf(stripped) != null) return null
        val model = lineup.picker.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped }
            ?: lineup.models.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped }
            ?: return null
        return lineup.providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun findClaude(selector: String): Pair<DoorProvider, DoorModel>? {
        val native = tiers.modelOf(ModelTierSuffix.strip(selector)) ?: return null
        val model = lineup.picker.firstOrNull { tiers.modelOf(ModelTierSuffix.strip(it.upstream)) == native }
            ?: lineup.models.firstOrNull { tiers.modelOf(ModelTierSuffix.strip(it.upstream)) == native }
            ?: return null
        return lineup.providers.firstOrNull { it.key == model.provider }?.let { it to model }
    }

    private fun findDesktopOnlyByUpstream(stripped: String): Pair<DoorProvider, DoorModel>? {
        val model = lineup.desktopModels.firstOrNull { ModelTierSuffix.strip(it.upstream) == stripped } ?: return null
        return lineup.desktopOnly.firstOrNull { it.key == model.provider }?.let { it to model }
    }
}
