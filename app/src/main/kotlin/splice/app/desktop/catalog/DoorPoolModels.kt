package splice.app.desktop.catalog

import splice.app.models.PoolCatalogRosters
import splice.app.models.PoolModelCoverage
import splice.app.provider.ServedProvider
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig

/** Only a qualified selector can identify a candidate independently of published rows. */
internal class DoorPoolModels(
    private val configs: Map<String, ProviderConfig>,
    private val pools: PoolCatalogRosters,
) {
    fun waiting(
        lineup: DesktopLineup,
        selector: String,
        allowed: ProviderSelection,
    ): Pair<ServedProvider, String>? {
        val (provider, model) = lineup.namedCandidate(selector)?.takeIf { allowed(it.first) } ?: return null
        val config = configs[provider.key] ?: return null
        return (provider to model).takeIf {
            config.dialect == Dialect.OPENAI_CHAT &&
                config.discovery.admits(model) &&
                pools.coverage(provider.booksKey) == PoolModelCoverage.INCOMPLETE
        }
    }
}

internal const val DOOR_MODEL_WAITING = "model availability is not known yet"
