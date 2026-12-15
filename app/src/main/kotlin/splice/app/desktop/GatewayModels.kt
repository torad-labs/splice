// NEW: head-catalog (docs/specs/door-default.md). The Splice gateway's answer to Claude Code's model discovery: every
// model the gateway routes, once, in `splice claude --json`'s order (DoorCatalog.picker, read at each request, so a
// sign-in, a sign-out or an expired login reaches the next listing with no restart), each labelled as that list labels
// it and described by the provider that serves it. The one list every session sees (Marcos, Nov 19, 2026: logins
// differ only in which models they serve, never in which models a session can see).
//
// The id of each row is one the gateway runs when a turn names it. A Claude model on the row the gateway's own routing
// of its bare Anthropic id lands on is listed by that bare id (`claude-opus-5-5`), so Claude Code folds it into the
// built-in alias row that resolves to it; a selector Claude Code would drop (no `claude` or `anthropic` in it, a
// hand-written discovery prefix) with `claude-` before it, which DesktopLineup.find reads back; every other row by its
// selector.
package splice.app.desktop

import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DoorCatalog
import splice.app.desktop.catalog.DoorModelAliases
import splice.client.desktop.GatewayDiscovery
import splice.client.desktop.GatewayModel

internal class GatewayModels {
    private val discovery = GatewayDiscovery()

    /** The gateway's models in [lineup], in its picker's order, each under its one canonical id and carrying its
     *  deduplicated aliases and what its provider's own list published of it. */
    fun of(lineup: DesktopLineup, catalog: DoorCatalog = DoorCatalog(lineup)): List<GatewayModel> {
        val aliases = DoorModelAliases(lineup, catalog.desktop)
        val byId = catalog.desktop.associate { it.desktopId to aliases.of(it) }
        val published = catalog.served.flatMap { model -> model.rows.map { model.pickerId(it) to model.fact.source } }
            .distinctBy { it.first }.toMap()
        return catalog.picker().map { row ->
            val id = discovery.idOf(row.model)
            GatewayModel(id, row.label, row.described, byId[row.model].orEmpty(), row.command, published[row.model])
        }
    }

    /** The one canonical id the gateway lists [selector] by, which a launch hands Claude Code as the model it starts
     *  on. [selector] itself when the lineup lists none. */
    fun idFor(lineup: DesktopLineup, selector: String): String {
        val canonical = lineup.canonicalId(selector)
        return if (canonical != selector || lineup.findAny(selector) != null) discovery.idOf(canonical) else selector
    }
}
