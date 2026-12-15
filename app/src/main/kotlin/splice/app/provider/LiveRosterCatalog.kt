// NEW: V4-440 — one immutable catalog snapshot for the latest roster and the accepted live windows.
package splice.app.provider

import splice.core.model.DiscoveredRoster
import splice.core.model.LiveWindows
import splice.core.model.ModelCatalog
import splice.core.model.PublishedRates
import splice.core.model.RateTable

/** Told once a window in force moved: an edit to splice.toml re-read (TopologyWindows), or the rows a local runtime
 *  serves (HeadBuildInputs.refreshLocalModels). */
internal fun interface WindowsMoved {
    fun moved()
}

/** The same provider/head join as boot, cached until an input changes: the roster, the declared windows, or the
 *  price table in use, which a row with no card of its own takes its price from. No endpoint or disk I/O here. */
internal class LiveRosterCatalog(
    private val ctx: ProviderBuild,
    private val windows: LiveWindows = LiveWindows { null },
) : LiveWindows {
    @Volatile private var snapshot: Snapshot? = null
    private val head = ctx.roster.selection ?: ctx.head

    internal fun attached(): ProviderBuild =
        ctx.copy(catalog = ctx.catalog.copy(windows = ctx.catalog.windows.copy(liveWindows = this)))

    override fun current(): ModelCatalog {
        val declared = windows.current()
        val roster = ctx.roster.discovered.rosterFor(ctx.key)
        val rates = PublishedRates.table()
        val previous = snapshot?.takeIf { it.matches(roster, declared, rates) }
        if (previous != null) return previous.catalog
        val catalog = catalog(roster, declared)
        snapshot = Snapshot(roster, declared, rates, catalog)
        return catalog
    }

    private fun catalog(roster: DiscoveredRoster, declared: ModelCatalog?): ModelCatalog {
        if (declared == null) {
            return ctx.providerCfg.catalogFor(
                head,
                ctx.cfg.contextWindowOverride,
                roster.models,
                roster.live,
                publishedOnly = roster.authoritative,
            )
        }
        // Only window declarations move with TOML. Rates, labels, auth and the declared roster remain boot decisions.
        // Rejoining discovery applies a head window to new models without raising their published ceilings.
        val exact = declared.models.associate { it.id to it.contextWindow }
        val provider = ctx.providerCfg.copy(
            models = ctx.providerCfg.models.map { row ->
                exact[row.id]?.let { row.copy(contextWindow = it) } ?: row
            },
            extraWindows = declared.windows.extraWindows,
            windowRules = declared.windows.windowRules,
            defaultContextWindow = declared.defaultContextWindow,
        )
        val windowed = head.resolved(contextWindow = declared.windows.headWindow)
        return provider.catalogFor(
            windowed,
            declared.windows.headWindow ?: 0L,
            roster.models,
            roster.live,
            publishedOnly = roster.authoritative,
        )
    }

    private data class Snapshot(
        val roster: DiscoveredRoster,
        val windows: ModelCatalog?,
        val rates: RateTable,
        val catalog: ModelCatalog,
    ) {
        fun matches(current: DiscoveredRoster, declared: ModelCatalog?, prices: RateTable): Boolean =
            roster.authoritative == current.authoritative && roster.models === current.models &&
                roster.live === current.live && windows === declared && rates === prices
    }
}
