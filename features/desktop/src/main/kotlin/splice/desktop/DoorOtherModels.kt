// NEW: the models a door caller could ask in place of the one a turn asked, which the line of a request too long for
// that model names so a person can switch and send again. They are the models the caller's own list shows, by the id
// that list names each, with the window the catalog publishes for it.
package splice.desktop

import splice.core.failure.ModelRoom
import splice.core.failure.OtherModels
import splice.core.topology.desktop.DesktopConfig
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog

internal class DoorOtherModels(private val desktop: DesktopConfig) {
    /** Every model [caller] lists in [lineup] but the one [route] runs. The list is built when a line reads it. */
    fun of(caller: DoorCaller, lineup: DesktopLineup, route: DoorRoute): OtherModels = OtherModels {
        val catalog = DoorCatalog(lineup, desktop)
        val listed = if (caller is DesktopCaller) catalog.desktop else catalog.door
        val asked = lineup.canonicalOf(route.provider, route.upstream)
        listed.filter { it.desktopId != asked && it.fact.contextWindow > 0 }
            .map { ModelRoom(it.desktopId, it.fact.contextWindow) }
    }
}
