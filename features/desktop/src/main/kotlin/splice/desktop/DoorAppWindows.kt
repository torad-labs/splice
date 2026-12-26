package splice.desktop

import io.ktor.http.Headers
import splice.client.desktop.ANTHROPIC_BETA_HEADER
import splice.client.desktop.APP_MODE_HEADER
import splice.client.desktop.DesktopAppWindow
import splice.core.model.ModelServeWindows
import splice.core.model.ModelTierSuffix
import splice.core.topology.desktop.DesktopConfig
import splice.desktop.catalog.DesktopLineup

/** The request identifies app mode before routing; the routed row tells us which variants the client can pick. */
internal class DoorAppWindows(desktop: DesktopConfig) {
    private val windows = DesktopAppWindow(desktop)

    public fun app(headers: Headers): Boolean = windows.app(headers[APP_MODE_HEADER])

    public fun resolve(headers: Headers, ask: DoorAsk, lineup: DesktopLineup, route: DoorRoute): DoorAsk {
        if (!ask.appMode) return ask
        val beta = headers.getAll(ANTHROPIC_BETA_HEADER).orEmpty().joinToString(",")
        val id = ModelTierSuffix.strip(route.upstream)
        val published = lineup.catalog.models.firstOrNull { it.provider == route.provider.key && it.id == id }
        val served = ModelServeWindows.forRow(route.provider.catalog, route.upstream)
            .takeIf { it > 0 } ?: published?.contextWindow ?: 0L
        val advertised = published?.runtimeWindow ?: published?.contextWindow
        val window = windows.of(headers[APP_MODE_HEADER], beta, ask.model, served, advertised)
        return ask.copy(appWindow = window)
    }
}
