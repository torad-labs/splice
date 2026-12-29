package splice.core.topology.catalog

import splice.core.model.CatalogWindows
import splice.core.model.CodexCompactionReserves
import splice.core.model.DiscoveredModel
import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.AuthKind
import splice.core.topology.DEFAULT_WINDOW_FLOOR
import splice.core.topology.ProviderConfig

/** A single override, when present, governs declared windows and prefix rules on this catalog. */
internal class ProviderCatalogWindows(private val provider: ProviderConfig) {
    fun default(window: Long?, rows: List<ModelEntry>): Long = window
        ?: provider.defaultContextWindow.takeIf { it > 0 }
        ?: rows.firstOrNull()?.contextWindow
        ?: DEFAULT_WINDOW_FLOOR

    fun at(window: Long?, discovered: List<DiscoveredModel> = emptyList()): CatalogWindows = CatalogWindows(
        extraWindows = provider.extraWindows.map { entry ->
            entry.copy(contextWindow = cappedLocal(entry.id, window ?: entry.contextWindow, discovered))
        },
        windowRules = window?.let { n -> provider.windowRules.map { it.copy(contextWindow = n) } }
            ?: provider.windowRules,
        headWindow = window,
        compactionReserveDefaults = CodexCompactionReserves.takeIf { provider.auth.kind == AuthKind.ChatgptOAuth.wire },
    )

    private fun cappedLocal(id: String, declared: Long, discovered: List<DiscoveredModel>): Long {
        if (!provider.isLocal) return declared
        val served = RuntimeListedWindow(discovered).of(id)
        return if (served != null) minOf(declared, served) else declared
    }
}

/** The window a runtime lists for a model. */
internal class RuntimeListedWindow(private val discovered: List<DiscoveredModel>) {
    /** What the first of [discovered] that [id] spells, tier suffix or not, says it serves; null when it says none. */
    fun of(id: String): Long? {
        val bare = ModelTierSuffix.strip(id)
        return discovered.firstOrNull { bare in it.spellings }?.contextWindow?.takeIf { it > 0 }
    }
}
