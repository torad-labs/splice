package splice.app.provider

import splice.app.auth.HeadModelsSource
import splice.app.models.PoolCatalogRosters
import splice.core.model.DiscoveredRoster

/** Live pools own membership for their keys; other keys keep using their credentialed endpoint. */
internal class PoolAwareHeadModels(
    endpoint: HeadModelsSource,
    private val pools: PoolCatalogRosters,
) : HeadModelsSource by endpoint {
    override fun authoritativeRosterFor(key: String): DiscoveredRoster? =
        pools.takeIf { it.owns(key) }?.rosterFor(key)
}
