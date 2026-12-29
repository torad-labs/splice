// NEW: LAYOUT-01 — the configuration capability's routes: the layered knobs and the topology file
// (features/configuration).
package splice.app.control.mount

import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import splice.app.control.SetupPorts
import splice.app.head.HeadRemoval
import splice.configuration.knobs.ConfigRoutes
import splice.configuration.topology.TopologyRoutes
import splice.configuration.topology.TopologyStale
import splice.http.JsonBody
import splice.storage.config.ConfigService
import splice.topology.TopologyWriterSource

internal class ConfigurationMount(
    config: ConfigService,
    topologyStale: TopologyStale,
    ports: SetupPorts,
    private val guard: ControlGuard,
    private val removal: HeadRemoval,
) {
    private val writer = TopologyWriterSource { ports.topology }
    private val configRoutes = ConfigRoutes(config, JsonBody(), writer)
    private val topologyRoutes = TopologyRoutes(writer, topologyStale)

    fun register(route: Route) {
        route.get("/api/config") {
            // JW-06: ?head=<key> folds that head's override layer into `effective`.
            guard.guarded(call) {
                ControlReplies.respond(call, configRoutes.configJson(call.request.queryParameters["head"]))
            }
        }
        route.patch("/api/config") {
            guard.guarded(call) { configRoutes.patchConfig(call, call.request.queryParameters["head"]) }
        }
        route.get("/api/heads/retired") { guard.guarded(call) { removal.retiredList().send(call) } }
        route.get("/api/heads/{key}/removal") {
            guard.guarded(call) { removal.read(call.parameters["key"].orEmpty()).send(call) }
        }
        route.delete("/api/heads/{key}") {
            guard.guarded(call) {
                val anyway = call.request.queryParameters["anyway"] == "true"
                removal.remove(call.parameters["key"].orEmpty(), anyway).send(call)
            }
        }
        route.get("/api/topology") { guard.guarded(call) { topologyRoutes.read().send(call) } }
        route.post("/api/topology/remove-lines") {
            guard.guarded(call) { topologyRoutes.removeLines(call.receiveText()).send(call) }
        }
        route.put("/api/topology") { guard.guarded(call) { topologyRoutes.write(call.receiveText()).send(call) } }
    }
}
