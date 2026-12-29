// The daemon's side of routing: where each server runs for each launch, asked once and kept, and a start when nothing
// listens. Every daemon call is retried while the daemon cannot be reached, up to a budget, so a daemon swap delays
// a session's first call and never fails it.
package splice.hub.replace

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.hub.handshake.CANDIDATE_SHARED
import splice.hub.http.JsonText
import splice.hub.http.NOT_FOUND
import splice.hub.http.OK
import splice.hub.http.Rpc
import splice.hub.io.Clock
import splice.hub.io.Ids
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.Timers

/** Where one server for one launch runs, as the daemon said. */
data class Route(val server: String, val launch: String) {
    var socket: String? = null
    var generation: String? = null
    var shared = true
    var listing: String? = null
    val waiters = ArrayList<(String?) -> Unit>()

    fun key(): RouteKey = RouteKey(server, launch)
}

/** Candidate holder supplied by the daemon from its current canonical configured tuple. */
data class ReplacementCandidate(val socket: String, val tuple: String, val generation: String, val shared: Boolean) {
    /** Writes the fields the saved drain and the management view both name a candidate by. */
    internal fun write(out: JsonObjectBuilder) {
        out.put(CANDIDATE_SOCKET, socket)
        out.put(CANDIDATE_TUPLE, tuple)
        out.put(CANDIDATE_GENERATION, generation)
        out.put(CANDIDATE_SHARED, shared)
    }
}

class Routes(
    private val daemon: Daemon,
    private val timers: Timers,
    private val clock: Clock,
    private val changed: () -> Unit,
) {
    private val known = HashMap<RouteKey, Route>()
    private val toldRoots = HashSet<RouteKey>()
    private val keyCodec = RouteKeyCodec()
    private val requests = RouteRequests(daemon, timers, clock)
    private val generations = RouteGenerations(requests, changed)

    /** Asks the daemon which holder generation serves a socket. */
    internal val attest: (String, (String?) -> Unit) -> Unit = generations::attest
    internal val ownership = RouteOwnership(known)
    internal val replacements = RouteReplacements(known, requests, daemon, timers, clock)
    internal val pins = RoutePins(daemon)

    fun of(server: String, launch: String): Route =
        known.getOrPut(RouteKey(server, launch)) { Route(server, launch) }

    fun byKey(key: RouteKey): Route? = known[key]

    fun generation(socket: String): String? = known.values.firstOrNull { it.socket == socket }?.generation

    /** Forgets where the holder at [socket] was, once it is gone: the next call asks the daemon again, so a launch
     *  follows a changed plan (a new sharing choice, a new server version) instead of the socket it resolved first.
     *  The kept tool list goes too: the daemon names it again, or another when the plan changed. */
    fun forget(socket: String) {
        known.values.filter { it.socket == socket }.forEach {
            it.socket = null
            it.generation = null
            it.listing = null
        }
        changed()
    }

    /** Drops the routes of launches whose process ended, except the [kept] ones, those to a [busy] holder and those
     *  still being resolved: a holder with a call out is reconnected by the generation its route names, and an
     *  initialize still waiting binds its session to the route it began with. */
    fun prune(kept: Set<RouteKey>, busy: Set<String>) {
        val ended = known.filter { (key, route) ->
            val needed = route.waiters.isNotEmpty() || route.socket in busy
            !needed && key.launch.toIntOrNull()?.let(Ids::running) == false
        }.keys - kept
        known.keys.removeAll(ended)
        toldRoots.removeAll(ended)
    }

    /** The daemon's answer for where [route]'s server runs; asked once, then kept. Waits while the daemon is down. */
    fun resolve(route: Route, then: (String?) -> Unit) {
        if (route.socket != null) return then(null)
        route.waiters += then
        if (route.waiters.size > 1) return
        requests.ask(route, "/api/mcp/hub/resolve", RESOLVE_BUDGET) { status, body ->
            val words = resolved(route, status, body)
            val waiting = route.waiters.toList()
            route.waiters.clear()
            waiting.forEach { it(words) }
        }
    }

    /** The daemon's resolve answer placed on [route]: null when it says where, else the words for the session. */
    private fun resolved(route: Route, status: Int, body: String): String? =
        when (status) {
            OK -> null.also { place(route, body) }
            NOT_FOUND -> Rpc.daemonWords(body) ?: "splice does not run ${route.server} for this session"
            else -> Rpc.daemonWords(body) ?: "the splice daemon did not answer where ${route.server} runs"
        }

    /** Asks the daemon to start [route]'s holder: [then] gets null once it listens, else the daemon's words. */
    fun start(route: Route, then: (String?) -> Unit) {
        requests.ask(route, "/api/mcp/hub/start", START_BUDGET) { status, body ->
            if (status == OK) {
                place(route, body)
                then(null)
            } else {
                then(Rpc.daemonWords(body) ?: "the splice daemon did not start ${route.server}")
            }
        }
    }

    /** Hands the daemon a server's first tools/list answer, kept for the next session's listing. */
    fun keepListing(route: Route, init: JsonObject, tools: JsonElement) {
        val body = buildJsonObject {
            put(SERVER, route.server)
            put(LAUNCH, route.launch)
            put("initialize", init)
            put("tools", tools)
        }
        daemon.call("/api/mcp/hub/listing", Rpc.encode(body)) { _, _ -> }
    }

    /** Tells the daemon, once per route, that its shared server asked for roots, so the planner records it and the next
     *  connection starts a per-session copy. A lost call is told again the next time the server asks. */
    fun rootsAsked(route: Route) {
        if (!toldRoots.add(route.key())) return
        val body = buildJsonObject {
            put(SERVER, route.server)
            put(LAUNCH, route.launch)
        }
        daemon.call("/api/mcp/hub/roots", Rpc.encode(body)) { status, _ ->
            if (status !in OK..NO_CONTENT) toldRoots.remove(route.key())
        }
    }

    fun restore(saved: JsonObject?) {
        saved?.forEach { (key, value) ->
            val routeBody = value as? JsonObject ?: return@forEach
            val server = Rpc.str(routeBody, SERVER) ?: return@forEach
            val launch = Rpc.str(routeBody, LAUNCH).orEmpty()
            val route = Route(server, launch)
            route.socket = Rpc.str(routeBody, SOCKET)
            route.generation = Rpc.str(routeBody, GENERATION)
            route.shared = Rpc.bool(routeBody, SHARED) ?: true
            route.listing = Rpc.str(routeBody, LISTING)
            known[keyCodec.parse(key) ?: route.key()] = route
        }
    }

    /** Older front state lacked generations, so attest each saved socket without re-resolving its current configuration. */
    fun refreshGenerations() {
        known.values.filter { it.socket != null && it.generation == null }.forEach(generations::refresh)
    }

    internal fun state(overrides: Map<RouteKey, RoutePatch> = emptyMap()): JsonObject =
        JsonObject(
            known.entries.associate { (key, route) ->
                val patch = overrides[key]
                key.wire() to buildJsonObject {
                    put(SERVER, route.server)
                    put(LAUNCH, route.launch)
                    put(SOCKET, if (patch != null) patch.socket else route.socket)
                    put(GENERATION, if (patch != null) patch.generation else route.generation)
                    put(SHARED, route.shared)
                    put(LISTING, if (patch != null) patch.listing else route.listing)
                }
            },
        )

    private fun place(route: Route, body: String) {
        val parsed = JsonText.objectOrNull(body) ?: return
        route.socket = Rpc.str(parsed, SOCKET) ?: route.socket
        route.generation = Rpc.str(parsed, GENERATION)
        route.shared = Rpc.bool(parsed, SHARED) ?: true
        route.listing = Rpc.str(parsed, LISTING)
        changed()
    }
}

internal const val SERVER = "server"
internal const val LAUNCH = "launch"
internal const val SOCKET = "socket"
internal const val SHARED = "shared"
internal const val LISTING = "listing"
internal const val OLD_SOCKET = "old_socket"
internal const val OLD_GENERATION = "old_generation"
internal const val CANDIDATE_SOCKET = "candidate_socket"
internal const val CANDIDATE_TUPLE = "candidate_tuple"
internal const val CANDIDATE_GENERATION = "candidate_generation"
internal const val TUPLE = "tuple"
internal const val GENERATION = "generation"
internal const val ATTEST = "/api/mcp/hub/attest"
internal const val REPLACEMENT_START = "/api/mcp/hub/replacement/start"
internal const val REPLACEMENT_COMMIT = "/api/mcp/hub/replacement/commit"
internal const val REPLACEMENT_RETIRE = "/api/mcp/hub/replacement/retire"
internal const val REPLACEMENT_ROLLBACK = "/api/mcp/hub/replacement/rollback"
internal const val REPLACEMENT_EXIT = "/api/mcp/hub/replacement/exit"
internal const val RESOLVE_BUDGET = 30_000L
internal const val START_BUDGET = 60_000L
internal const val RETRY = 250L
internal const val EXIT_RETRY = 250L
internal const val NO_CONTENT = 204
