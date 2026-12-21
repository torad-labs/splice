package splice.desktop.testing

import splice.desktop.DoorAsk
import splice.desktop.DoorProvider
import splice.desktop.DoorRouting
import splice.desktop.catalog.DesktopLineup

/** Keep the router's session history between assertions, returning only the selection. */
class DoorRoutingFixture {
    private val routes = DoorRouting()

    fun of(lineup: DesktopLineup, ask: DoorAsk, default: String?, named: Boolean): Selection? =
        routes.of(lineup, ask, default, named)?.let { Selection(it.provider, it.upstream, it.canonicalId) }

    data class Selection(val provider: DoorProvider, val upstream: String, val canonicalId: String?)
}
