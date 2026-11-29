package splice.models.list

import kotlinx.serialization.json.JsonObject
import splice.core.model.DiscoveredModel
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.wire.ANTHROPIC_VERSION_HEADER
import splice.models.discovery.DiscoveryFacts
import java.util.TreeMap

private const val ANTHROPIC_VERSION_DEFAULT = "2023-06-01"

/** A row from a published models endpoint, with the provider's original public fields intact. */
public data class ListedModel(val id: String, val fields: JsonObject)

/** The wire rules shared by discovery and live member model observations. */
public object ModelList {
    private val parser = UpstreamRosterParser()

    /** List defaults and the resolved credential yield to the operator's configured list headers. */
    public fun headers(provider: ProviderConfig, carried: Map<String, String>): Map<String, String> =
        TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
            put("Accept", "application/json")
            if (provider.dialect == Dialect.ANTHROPIC_PASSTHROUGH) {
                put(ANTHROPIC_VERSION_HEADER, ANTHROPIC_VERSION_DEFAULT)
            }
            putAll(carried)
            putAll(provider.staticHeaders)
        }

    /** Published rows that can serve a turn, with the same facts as direct endpoint discovery. */
    public fun discoveryModels(rows: List<ListedModel>): List<DiscoveredModel> =
        rows.mapNotNull { DiscoveryFacts.usable(parser.model(it.fields)) }

    /** Null is an unreadable answer; a valid empty roster is an empty list. */
    public fun rows(body: String): List<ListedModel>? {
        val roster = parser.parse(body, "model endpoint") as? UpstreamRoster.Published ?: return null
        return roster.models.map { ListedModel(it.id, it.fields) }
    }
}
