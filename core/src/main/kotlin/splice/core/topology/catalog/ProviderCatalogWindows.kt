package splice.core.topology.catalog

import splice.core.model.CatalogWindows
import splice.core.model.CodexCompactionReserves
import splice.core.model.ModelEntry
import splice.core.topology.AuthKind
import splice.core.topology.DEFAULT_WINDOW_FLOOR
import splice.core.topology.ProviderConfig

/** A single override, when present, governs declared windows and prefix rules on this catalog. */
internal class ProviderCatalogWindows(private val provider: ProviderConfig) {
    fun default(window: Long?, rows: List<ModelEntry>): Long = window
        ?: provider.defaultContextWindow.takeIf { it > 0 }
        ?: rows.firstOrNull()?.contextWindow
        ?: DEFAULT_WINDOW_FLOOR

    fun at(window: Long?): CatalogWindows = CatalogWindows(
        extraWindows = window?.let { n -> provider.extraWindows.map { it.copy(contextWindow = n) } }
            ?: provider.extraWindows,
        windowRules = window?.let { n -> provider.windowRules.map { it.copy(contextWindow = n) } }
            ?: provider.windowRules,
        headWindow = window,
        compactionReserveDefaults = CodexCompactionReserves.takeIf { provider.auth.kind == AuthKind.ChatgptOAuth.wire },
    )
}
