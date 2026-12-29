// NEW: the modes' routes (modes/README.md): `GET /api/modes` lists every mode splice found, whether each is on for
// every head and per head, and its tools, behind the management key. A switch of an mcp mode brings Claude Desktop's
// configuration up to date with it (DaemonDesktop.publishAgain), as a daemon start does.
package splice.app.modes

import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.app.control.ModeMountPorts
import splice.app.control.api.ControlBodies
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.ControlReplies
import splice.app.control.mount.Door
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.http.JsonReply
import splice.modes.api.FoundMode
import splice.modes.api.ModeKind
import splice.modes.api.ModeStore
import splice.modeshost.DaemonModes
import splice.modeshost.FolderModes
import splice.modeshost.ModeHostServices
import splice.modeshost.ModeRawRouteCall
import splice.modeshost.ModeRouteCall
import splice.modeshost.ModeRoutePaths
import splice.modeshost.ModeRows
import splice.modeshost.ModeSwitch
import splice.modeshost.Switched

private const val MODES_NOT_LOADED = "this daemon has not loaded its modes"

internal class ModesMount(private val ports: ModeMountPorts, private val guard: ControlGuard) {
    private val paths = ModeRoutePaths()

    fun register(route: Route) {
        route.get("/api/modes") {
            guard.guarded(call) { withModes(call) { ControlReplies.respond(call, ModeRows(it).all().toString()) } }
        }
        route.put("/api/modes/{name}") { guard.guarded(call) { withModes(call) { switch(call, it) } } }
    }

    /** Every mode's own routes, under their exact paths, behind the same key, registered after every route of
     *  splice's own. A mode whose path is taken is not among them: ModeBoot left it out. The routing is built when the
     *  server starts, after ControlPlane assigned the modes. */
    fun registerRoutes(route: Route) {
        val modes = ports.modes ?: return
        // Keep Ktor's selectors (including parameterized visual feeds and pages) for permanent routes.
        val folder = modes.folder
        val host = ModeHostServices(ports.modLaunches) { ports.serverMode?.mode()?.nativeKeys }
        modes.catalog.modes.filterNot { folder?.discovered(it) == true }.forEach { mode ->
            mode.handler.routes.forEach { declared ->
                val served = ModeRouteCall(mode.name, declared, modes.store(mode.name))
                route.route(declared.path, HttpMethod.parse(declared.method.uppercase())) {
                    handle { guard.guarded(call) { served.answer(call) } }
                }
            }
            mode.rawRoutes.forEach { declared ->
                val served = ModeRawRouteCall(mode.name, declared, modes.store(mode.name), host)
                route.route(declared.path, HttpMethod.parse(declared.method.uppercase())) {
                    handle { guard.guarded(call, Door.MANAGEMENT_KEY) { served.answer(call) } }
                }
            }
        }
        if (folder != null || modes.projectModes != null) dynamic(route, modes, folder, host)
    }

    /** A project route never takes a path splice, a pinned mode or the operator's folder already answers. */
    private fun dynamic(route: Route, modes: DaemonModes, folder: FolderModes?, host: ModeHostServices) {
        // A last-resort match, not a Ktor mutation on each reload. Select one immutable generation per call.
        route.route("/api/{modePath...}") {
            handle {
                val path = call.request.path()
                val method = call.request.httpMethod.value
                val discovered = folder?.let { it.catalog.modes.filter(it::discovered) }.orEmpty()
                val global = discovered.firstNotNullOfOrNull { mode ->
                    declared(mode, path, method, host) { modes.store(mode.name) }
                }
                when (val served = global ?: projectRoute(modes, path, method, host)) {
                    null -> call.respond(HttpStatusCode.NotFound)
                    is ModeHandler.Ambiguous -> guard.guarded(call, Door.MANAGEMENT_KEY) {
                        JsonReply(HttpStatusCode.Conflict, ControlBodies.errorJson(served.reason)).send(call)
                    }
                    is ModeHandler.Exact -> guard.guarded(call) { served.served.answer(call) }
                    is ModeHandler.Raw -> guard.guarded(call, Door.MANAGEMENT_KEY) { served.served.answer(call) }
                }
            }
        }
    }

    // Management requests name no project. Compare concrete matches, not pattern strings:
    // /items/{id} and /items/latest collide only on the latter request. Never dispatch by root order.
    private fun projectRoute(modes: DaemonModes, path: String, method: String, host: ModeHostServices): ModeHandler? {
        val jars = modes.projectModes ?: return null
        var match: ModeHandler? = null
        for ((root, mode) in jars.served()) {
            val next = declared(mode, path, method, host) { modes.store(jars.store(root, mode)) } ?: continue
            if (match != null) return ModeHandler.Ambiguous(method)
            match = next
        }
        return match
    }

    private inline fun declared(
        mode: FoundMode,
        path: String,
        method: String,
        host: ModeHostServices,
        store: () -> ModeStore,
    ): ModeHandler? {
        val exact = mode.handler.routes.firstOrNull { matches(it.path, path) && it.method.equals(method, true) }
        if (exact != null) return ModeHandler.Exact(ModeRouteCall(mode.name, exact, store()))
        val raw = mode.rawRoutes.firstOrNull { matches(it.path, path) && it.method.equals(method, true) }
        if (raw != null) return ModeHandler.Raw(ModeRawRouteCall(mode.name, raw, store(), host))
        return null
    }

    private fun matches(pattern: String, path: String): Boolean = paths.params(pattern, path) != null

    private sealed class ModeHandler {
        class Exact(val served: ModeRouteCall) : ModeHandler()
        class Raw(val served: ModeRawRouteCall) : ModeHandler()

        class Ambiguous(method: String) : ModeHandler() {
            val reason = "ambiguous project route: multiple trusted project modes match $method at this path; " +
                "give them distinct paths"
        }
    }

    /** PUT /api/modes/<name>: the switch written, the mode's row as it is after it, and in `not_published` each
     *  Desktop library that could not be brought up to date with it, with why. */
    private suspend fun switch(call: ApplicationCall, modes: DaemonModes) {
        val name = call.parameters["name"].orEmpty()
        val body = call.receiveText().takeIf(String::isNotBlank)?.let { text ->
            Cancellables.runCatchingCancellable { Json.parseToJsonElement(text) }.getOrElse { failure ->
                HandledFailures.record("modes.mount.parse_body", failure)
                JsonNull
            }
        }
        when (val switched = ModeSwitch(modes).put(name, body, ports.topology)) {
            is Switched.Done -> {
                // An mcp mode is one of Claude Desktop's MCP servers while it is on: its configuration follows now,
                // for Desktop to read at its next start.
                val mcp = switched.mode.manifest.kind == ModeKind.MCP
                val unwritten = if (mcp) ports.desktop?.publishAgain().orEmpty() else emptyList()
                val row = ModeRows(modes).row(switched.mode)
                val said = JsonObject(row + ("not_published" to JsonArray(unwritten.map(::JsonPrimitive))))
                ControlReplies.respond(call, said.toString())
            }
            is Switched.Refused -> JsonReply(
                HttpStatusCode.fromValue(switched.status),
                ControlBodies.errorJson(switched.error),
            ).send(call)
        }
    }

    private suspend fun withModes(call: ApplicationCall, answer: ModesAnswer) {
        val modes = ports.modes
        if (modes == null) {
            JsonReply(HttpStatusCode.ServiceUnavailable, ControlBodies.errorJson(MODES_NOT_LOADED)).send(call)
        } else {
            answer.with(modes)
        }
    }
}

/** What a modes route answers, given the daemon's modes. */
internal fun interface ModesAnswer {
    suspend fun with(modes: DaemonModes)
}
