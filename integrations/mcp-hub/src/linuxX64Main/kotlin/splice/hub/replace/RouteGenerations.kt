package splice.hub.replace

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.hub.http.JsonText
import splice.hub.http.OK
import splice.hub.http.Rpc

/** Attests legacy routes by their retained socket, without resolving a changed launch configuration. */
internal class RouteGenerations(
    private val requests: RouteRequests,
    private val changed: () -> Unit,
) {
    fun refresh(route: Route) {
        val socket = route.socket ?: return
        request(socket) { status, body -> refreshed(route, socket, status, body) }
    }

    fun attest(socket: String, then: (String?) -> Unit) {
        request(socket) { status, body ->
            val record = JsonText.objectOrNull(body)
            val generation = Rpc.str(record, GENERATION)
            then(generation?.takeIf { status == OK && Rpc.str(record, SOCKET) == socket })
        }
    }

    private fun request(socket: String, then: (Int, String) -> Unit) =
        requests.post(ATTEST, buildJsonObject { put(SOCKET, socket) }, RESOLVE_BUDGET, then)

    private fun refreshed(route: Route, socket: String, status: Int, body: String) {
        if (status != OK || route.socket != socket) return
        val attested = JsonText.objectOrNull(body)
        if (Rpc.str(attested, SOCKET) != socket) return
        route.generation = Rpc.str(attested, GENERATION) ?: return
        changed()
    }
}

/** Aligns only routes that still name the exact generation a fresh holder attestation replaced. */
internal class RouteOwnership(private val known: Map<RouteKey, Route>) {
    fun owns(socket: String, generation: String): Boolean =
        known.values.any { it.socket == socket && it.generation == generation }

    fun adopt(socket: String, prior: String?, generation: String) {
        known.values
            .filter { route -> route.socket == socket && route.generation == prior }
            .forEach { route ->
                route.generation = generation
                route.listing = null
            }
    }

    fun applyPatches(overrides: Map<RouteKey, RoutePatch>) {
        overrides.forEach { (key, patch) ->
            known[key]?.let { route ->
                route.socket = patch.socket
                route.generation = patch.generation
                route.listing = patch.listing
            }
        }
    }
}
