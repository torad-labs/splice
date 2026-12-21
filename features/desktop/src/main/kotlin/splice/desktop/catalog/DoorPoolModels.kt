package splice.desktop.catalog

import splice.core.pool.PoolModelCoverage
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.desktop.DoorPoolRosters
import splice.desktop.DoorProvider

/** Only a qualified selector can identify a candidate independently of published rows. */
public class DoorPoolModels(
    private val configs: Map<String, ProviderConfig>,
    private val pools: DoorPoolRosters,
) {
    public fun waiting(
        lineup: DesktopLineup,
        selector: String,
        allowed: ProviderSelection,
    ): Pair<DoorProvider, String>? {
        val (provider, model) = lineup.namedCandidate(selector)?.takeIf { allowed(it.first) } ?: return null
        val config = configs[provider.key] ?: return null
        return (provider to model).takeIf {
            config.dialect == Dialect.OPENAI_CHAT &&
                config.discovery.admits(model) &&
                pools.coverage(provider.booksKey) == PoolModelCoverage.INCOMPLETE
        }
    }
}

internal const val DOOR_MODEL_WAITING: String = "model availability is not known yet"
