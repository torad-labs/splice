package splice.app.models

import splice.core.model.DiscoveredModel
import splice.core.model.DiscoveredRoster
import splice.core.model.HeadDiscoveredModels
import splice.core.pool.PoolModelCoverage
import splice.desktop.DoorPoolRosters
import splice.models.list.ListedModel
import splice.models.list.ModelList
import splice.server.pool.UpstreamModelSnapshot
import java.util.concurrent.ConcurrentHashMap

internal fun interface PoolModelSnapshots {
    fun of(provider: String): UpstreamModelSnapshot?
}

/** Catalog readers use books/head keys; the pool has one reading per provider, even before it has any members. */
internal class PoolCatalogRosters(
    private val keys: Map<String, String>,
    private val snapshots: PoolModelSnapshots,
) : HeadDiscoveredModels, DoorPoolRosters {
    private val decoded = ConcurrentHashMap<String, Projection>()
    private val empty = DiscoveredRoster(emptyList(), emptyList())
    private val pending = empty.copy(authoritative = true)

    override fun owns(key: String): Boolean = key in keys

    /** Null means this is not an authoritative live pool, including explicit discovery opt-out. */
    override fun coverage(key: String): PoolModelCoverage? =
        keys[key]?.let { snapshots.of(it)?.coverage ?: PoolModelCoverage.INCOMPLETE }

    override fun forHead(key: String): List<DiscoveredModel> = rosterFor(key).models

    override fun rosterFor(key: String): DiscoveredRoster {
        val provider = keys[key] ?: return empty
        val rows = snapshots.of(provider)?.models.orEmpty()
        if (rows.isEmpty()) return pending
        val projection = decoded.compute(provider) { _, previous ->
            previous?.takeIf { it.rows == rows } ?: project(rows)
        }
        return checkNotNull(projection).roster
    }

    private fun project(rows: List<ListedModel>): Projection {
        val models = ModelList.discoveryModels(rows)
        return Projection(rows, DiscoveredRoster(models, models, authoritative = true))
    }

    private data class Projection(val rows: List<ListedModel>, val roster: DiscoveredRoster)
}
