package splice.models.list

import kotlinx.serialization.json.JsonObject
import splice.core.model.DiscoveredModel
import splice.core.topology.Dialect
import splice.models.discovery.DiscoveryFacts

/** A row from a published models endpoint, with the provider's original public fields intact, and the other names it
 *  answers to as discovery reads them: those it lists under `aliases`, and the undated one its dialect lists it under
 *  (Dialect.undated), which the fields do not carry. */
public data class ListedModel(val id: String, val fields: JsonObject, val aliases: List<String> = emptyList())

/** The wire rules shared by discovery and live member model observations. The headers a list is asked with are core's
 *  (ModelListHeaders), so `splice add` asks with the same ones. */
public object ModelList {
    private val parser = UpstreamRosterParser()

    /** Published rows that can serve a turn, with the same facts as direct endpoint discovery, the other names a row
     *  answers to included. */
    public fun discoveryModels(rows: List<ListedModel>): List<DiscoveredModel> =
        rows.mapNotNull { row ->
            val model = parser.model(row.fields)
            DiscoveryFacts.usable(model.copy(aliases = (model.aliases + row.aliases).distinct()))
        }

    /** Null is an unreadable answer; a valid empty roster is an empty list. Each row answers to the names a provider's
     *  own discovered list gives it, the undated one included ([undated]). */
    public fun rows(body: String, dialect: Dialect): List<ListedModel>? {
        val roster = undated(parser.parse(body, "model endpoint"), dialect) as? UpstreamRoster.Published ?: return null
        return roster.models.map { ListedModel(it.id, it.fields, it.aliases) }
    }

    /** [roster] with each model answering to the other name [dialect] lists it under too (Dialect.undated). Anthropic
     *  lists a model under its dated snapshot ID (`claude-haiku-4-5-20251001`), which its undated ID names too, so a
     *  row splice.toml declares under it covers the listing and the picker shows that model once, not twice under one
     *  name. Every list discovery reads is undated here: a provider's own (ModelsProbe) and a pool member's ([rows]). */
    internal fun undated(roster: UpstreamRoster, dialect: Dialect): UpstreamRoster = when {
        roster is UpstreamRoster.Published -> UpstreamRoster.Published(
            roster.models.map { model ->
                val bare = dialect.undated(model.id)
                if (bare == null || bare in model.aliases) model else model.copy(aliases = model.aliases + bare)
            },
        )
        else -> roster
    }
}
