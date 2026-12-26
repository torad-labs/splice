package splice.diagnostics.probe

import splice.core.model.DiscoveredModel
import splice.core.model.DiscoveredRoster
import splice.core.model.HeadDiscoveredModels
import java.util.concurrent.ConcurrentHashMap

/** The local runtime can supply a window, but never substitute its probe rows for an opted-in model list. */
public class LocalRosterWindows(private val published: HeadDiscoveredModels) : HeadDiscoveredModels by published {
    private val windows = ConcurrentHashMap<String, List<DiscoveredModel>>()
    private val joined = ConcurrentHashMap<String, Joined>()

    public fun update(key: String, models: List<DiscoveredModel>) {
        if (windows[key] != models) windows[key] = models
    }

    public fun legacyRows(key: String): List<DiscoveredModel> = windows[key].orEmpty()

    override fun forHead(key: String): List<DiscoveredModel> = rosterFor(key).models

    override fun metadataForHead(key: String): List<DiscoveredModel> =
        rosterFor(key).models.ifEmpty { legacyRows(key) }

    override fun rosterFor(key: String): DiscoveredRoster {
        val current = published.rosterFor(key)
        val measured = legacyRows(key)
        if (measured.isEmpty() || current.models.isEmpty()) return current
        joined[key]?.takeIf { it.matches(current, measured) }?.let { return it.roster }
        val byId = measured.associateBy(DiscoveredModel::id)
        val models = current.models.map { row ->
            val window = (byId[row.id] ?: byId[row.id.removeSuffix(":latest")] ?: byId["${row.id}:latest"])
                ?.contextWindow
            if (window != null && row.contextWindow != window) row.copy(contextWindow = window) else row
        }
        val roster = DiscoveredRoster(models, current.live)
        joined[key] = Joined(current, measured, roster)
        return roster
    }

    private data class Joined(
        val published: DiscoveredRoster,
        val windows: List<DiscoveredModel>,
        val roster: DiscoveredRoster,
    ) {
        fun matches(current: DiscoveredRoster, measured: List<DiscoveredModel>): Boolean =
            published.models === current.models && published.live === current.live && windows === measured
    }
}
