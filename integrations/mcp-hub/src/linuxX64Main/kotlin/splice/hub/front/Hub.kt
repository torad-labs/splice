// The hub front's sessions: each session's HTTP side, from initialize to its stream. It answers initialize from what
// it already knows, hands calls to the relay and asks the daemon, through the routes, only where a server is and to
// start one. All of it is kept in front.json, whose shape the daemon's sweep reads: "routes" by route key, "holders"
// by socket, active "drains" by target, and "sessions" as session id to route key.
package splice.hub.front

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import splice.hub.handshake.Holder
import splice.hub.handshake.HolderExitMark
import splice.hub.handshake.HolderPersistence
import splice.hub.handshake.Holders
import splice.hub.http.ACCEPTED
import splice.hub.http.BAD_REQUEST
import splice.hub.http.HttpConn
import splice.hub.http.JsonText
import splice.hub.http.NOT_ALLOWED
import splice.hub.http.NOT_FOUND
import splice.hub.http.OK
import splice.hub.http.Request
import splice.hub.http.Rpc
import splice.hub.http.UNAUTHORIZED
import splice.hub.http.UNAVAILABLE
import splice.hub.io.Clock
import splice.hub.io.Ids
import splice.hub.io.Loop
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.Links
import splice.hub.lifecycle.Timers
import splice.hub.relay.CANCELLED
import splice.hub.relay.NativeMcpResults
import splice.hub.relay.Relay
import splice.hub.replace.CheckpointOutcome
import splice.hub.replace.EXIT_RETRY
import splice.hub.replace.HubReplacements
import splice.hub.replace.ReplacementCheckpointProposal
import splice.hub.replace.Route
import splice.hub.replace.RouteKeyCodec
import splice.hub.replace.Routes

data class Session(val id: String, val route: Route) {
    var stream: HttpConn? = null
}

class Hub(
    private val files: HubFiles,
    daemon: Daemon,
    links: Links,
    private val timers: Timers,
    private val clock: Clock,
) {
    internal val sessions = HashMap<String, Session>()
    internal val routes = Routes(daemon, timers, clock, ::changed)
    internal val relay = Relay(sessions, routes, clock, ::changed, ::save, NativeMcpResults(files, clock))
    internal val holders = Holders(
        files,
        links,
        timers,
        clock,
        routes,
        relay,
        HolderPersistence(::changed, ::save, ::checkpointReplacement),
    )
    internal val replacements = HubReplacements(routes, holders, relay, timers, clock)
    internal val http = HubHttp(files, sessions, routes, holders, relay, ::save)

    /** Set while the front stops or upgrades, so the links it closes are not taken for lost holders. */
    var stopping: Boolean
        get() = holders.stopping
        set(value) {
            holders.stopping = value
        }

    fun inFlight(): Int = relay.inFlight

    /** The front exits after this, so each answer already begun ends in words, whether its call is at a holder or still
     *  waits for one. */
    fun stop(loop: Loop) {
        stopping = true
        loop.all().filterIsInstance<HttpConn>().forEach { it.failAnswer(FRONT_STOPPED) }
        save()
    }

    /** A stream carried across an exec, back on its session. */
    fun adoptStream(conn: HttpConn) {
        val session = conn.streamOf?.let(sessions::get) ?: return conn.close()
        session.stream = conn
        conn.onGone = { if (session.stream === conn) session.stream = null }
    }

    /** A holder connection carried across an exec. */
    fun adoptLink(fd: Int, socket: String, saved: ByteArray) = holders.links.adopt(fd, socket, saved)

    fun restore() {
        val saved = files.loadState() ?: return
        routes.restore(saved["routes"] as? JsonObject)
        routes.refreshGenerations()
        holders.links.restore(saved["holders"] as? JsonObject)
        holders.replacements.views.restore(saved["drains"] as? JsonObject)
        holders.replacements.all().forEach(holders.replacements.links::seed)
        val keyCodec = RouteKeyCodec()
        (saved["sessions"] as? JsonObject)?.forEach { (id, value) ->
            (value as? JsonPrimitive)?.contentOrNull
                ?.let(keyCodec::parse)
                ?.let(routes::byKey)
                ?.let { sessions[id] = Session(id, it) }
        }
        relay.restore(saved[RELAY] as? JsonObject, holders::remember)
        files.say("restored ${sessions.size} sessions")
    }

    fun save(): Boolean {
        val currentDrains = holders.replacements.all().associateBy { it.key() }
        return writeSnapshot(ReplacementCheckpointProposal(currentDrains)) == CheckpointOutcome.COMMITTED
    }

    internal fun checkpointReplacement(proposal: ReplacementCheckpointProposal): CheckpointOutcome =
        writeSnapshot(proposal)

    private fun writeSnapshot(proposal: ReplacementCheckpointProposal): CheckpointOutcome {
        val sessionRoutes = sessions.mapValues { (_, session) -> JsonPrimitive(session.route.key().wire()) }
        val state = buildJsonObject {
            put("routes", routes.state(proposal.routes))
            put("holders", holders.links.state(proposal.holders))
            put("drains", holders.replacements.views.state(proposal.drains))
            put("sessions", JsonObject(sessionRoutes))
            put(RELAY, relay.state())
        }
        return files.writeState(Rpc.encode(state))
    }

    fun reconcile() {
        relay.reconcileExits { holder, generation ->
            holders.links.reconnect(holder, generation)
            routes.replacements.confirmExit(
                holder.socket,
                generation,
                {
                    val pending = relay.awaitsExit(holder, generation)
                    if (pending) holders.links.reconnect(holder, generation)
                    pending || holders.exitPending(holder, generation)
                },
            ) { reconciledExit(holder, generation) }
        }
        reconcileHolderExits()
        replacements.reconcile()
    }

    /** Lifetime ownership outlives ledger settlement and is refreshed even if another coalesced subscriber ended. */
    private fun reconcileHolderExits() {
        holders.exitCandidates().forEach { (holder, generation) ->
            routes.replacements.confirmExit(
                holder.socket,
                generation,
                { holders.exitPending(holder, generation) },
            ) {
                if (holders.exitPending(holder, generation)) reconciledExit(holder, generation)
            }
        }
    }

    private fun reconciledExit(holder: Holder, generation: String) {
        when (holders.links.markExited(holder, generation)) {
            HolderExitMark.MARKED,
            HolderExitMark.REPLACED,
            -> {
                relay.exited(holder, generation)
                holders.replacements.retirements.oldExited(holder.socket, generation)
            }
            HolderExitMark.PERSISTENCE_FAILED -> {
                timers.at(clock.now() + EXIT_RETRY, ::reconcile)
            }
        }
    }

    fun keepAlive() {
        replacements.finish()
        reconcileHolderExits()
        sessions.values
            .filter { it.route.launch.toIntOrNull()?.let(Ids::running) == false }
            .toList()
            .forEach { session ->
                relay.retire(session, SESSION_EXPIRED)
                sessions.remove(session.id)
                session.stream?.close()
            }
        replacements.pruneRoutes(sessions.values.map { it.route.key() }.toSet())
        sessions.values.forEach { it.stream?.push(": keepalive\n\n") }
        holders.links.touch(relay.busy)
        save()
        timers.at(clock.now() + KEEPALIVE) { keepAlive() }
    }

    private fun changed() {
        if (save()) replacements.finish()
    }
}

internal class HubHttp(
    private val files: HubFiles,
    private val sessions: MutableMap<String, Session>,
    private val routes: Routes,
    private val holders: Holders,
    private val relay: Relay,
    private val save: () -> Boolean,
) {
    fun handle(conn: HttpConn, req: Request) {
        val server = req.path.removePrefix(PREFIX).takeIf { req.path.startsWith(PREFIX) && it.isNotEmpty() }
            ?: return conn.reply(NOT_FOUND, Rpc.error(JsonNull, "no such path"))
        if (!files.admits(req.path, req.headers)) return conn.reply(UNAUTHORIZED)
        val session = req.headers["mcp-session-id"]?.let(sessions::get)
        when (req.method) {
            "POST" -> post(conn, req, server, session)
            "GET" -> open(conn, session)
            "DELETE" -> end(conn, session)
            else -> conn.reply(NOT_ALLOWED)
        }
    }

    private fun post(conn: HttpConn, req: Request, server: String, session: Session?) {
        val msg = JsonText.objectOrNull(req.body)
            ?: return conn.reply(BAD_REQUEST, Rpc.error(JsonNull, "the body must be one JSON-RPC object"))
        if (Rpc.str(msg, Rpc.METHOD) == "initialize") {
            return initialize(conn, msg, server, req.headers["x-splice-launch"].orEmpty())
        }
        val bound = session?.takeIf { it.route.server == server }
            ?: return conn.reply(NOT_FOUND, Rpc.error(msg[Rpc.ID] ?: JsonNull, "no such session; initialize again"))
        dispatch(conn, req, bound, msg)
    }

    private fun dispatch(conn: HttpConn, req: Request, session: Session, msg: JsonObject) {
        val method = Rpc.str(msg, Rpc.METHOD)
        val id = msg[Rpc.ID]
        when {
            method != null && id != null -> request(conn, req, session, msg, id)
            method != null -> notification(conn, session, msg, method)
            id != null -> answer(conn, session, msg, id)
            else -> conn.reply(BAD_REQUEST, Rpc.error(JsonNull, "neither a request, a notification nor an answer"))
        }
    }

    private fun answer(conn: HttpConn, session: Session, msg: JsonObject, id: JsonElement) {
        if (relay.answer(session, msg, id) == false) {
            conn.reply(UNAVAILABLE)
        } else {
            conn.reply(ACCEPTED)
        }
    }

    private fun initialize(conn: HttpConn, msg: JsonObject, server: String, launch: String) {
        val id = msg[Rpc.ID] ?: JsonNull
        val route = routes.of(server, launch)
        if (holders.replacements.admissions.paused(route)) {
            return conn.reply(UNAVAILABLE, Rpc.error(id, DRAINING))
        }
        routes.resolve(route) { failure ->
            if (failure != null) return@resolve conn.reply(OK, Rpc.error(id, failure))
            if (holders.replacements.admissions.paused(route)) {
                return@resolve conn.reply(UNAVAILABLE, Rpc.error(id, DRAINING))
            }
            holders.links.knownInit(route) { init, why ->
                if (init == null) {
                    return@knownInit conn.reply(OK, Rpc.error(id, why ?: "the server did not start"))
                }
                val session = Session(Ids.session(), route)
                sessions[session.id] = session
                save()
                files.say("session ${session.id.take(SHORT)} for ${route.server} (launch '${route.launch}')")
                conn.reply(OK, Rpc.result(id, init), mapOf("Mcp-Session-Id" to session.id))
            }
        }
    }

    /** Forwards a session's request. A tools/call may run for minutes, and Claude Code gives up on a server it has
     *  heard nothing from for 60 seconds, so its answer begins now, before the holder is even up. */
    private fun request(conn: HttpConn, req: Request, session: Session, msg: JsonObject, id: JsonElement) {
        if (answeredImmediately(conn, session.route, msg, id)) return
        if (req.takesStream && Rpc.str(msg, Rpc.METHOD) == Rpc.TOOLS_CALL) conn.answerAsStream(id)
        routes.resolve(session.route) { unresolved ->
            if (unresolved != null) {
                conn.reply(OK, Rpc.error(id, unresolved))
            } else if (!answeredImmediately(conn, session.route, msg, id)) {
                callResolved(conn, session, msg, id)
            }
        }
    }

    /** Asked before the route is resolved, and again after: only then is a kept listing known for a route that had
     *  forgotten where its server runs. */
    private fun answeredImmediately(conn: HttpConn, route: Route, msg: JsonObject, id: JsonElement): Boolean {
        val pinged = Rpc.str(msg, Rpc.METHOD) == "ping"
        val paused = holders.replacements.admissions.paused(route)
        val cold = Rpc.listsTools(msg) && holders.links.of(route)?.ready != true
        val kept = if (cold) files.listing(route.listing) else null
        when {
            pinged -> conn.reply(OK, Rpc.result(id, JsonObject(emptyMap())))
            paused -> conn.reply(UNAVAILABLE, Rpc.error(id, DRAINING))
            kept != null -> conn.reply(OK, Rpc.result(id, kept))
        }
        return pinged || paused || kept != null
    }

    private fun callResolved(conn: HttpConn, session: Session, msg: JsonObject, id: JsonElement) {
        val route = session.route
        holders.links.live(route) { failure ->
            val holder = holders.links.of(route)
            if (failure != null || holder == null) {
                conn.reply(OK, Rpc.error(id, failure ?: "no holder"))
            } else if (holders.replacements.admissions.paused(route)) {
                conn.reply(UNAVAILABLE, Rpc.error(id, DRAINING))
            } else {
                relay.call(holder, conn, session, msg, id)
            }
        }
    }

    private fun notification(conn: HttpConn, session: Session, msg: JsonObject, method: String) {
        if (method == "notifications/initialized") return conn.reply(ACCEPTED)
        if (holders.replacements.admissions.paused(session.route) && method != CANCELLED) {
            return conn.reply(UNAVAILABLE)
        }
        val holder = holders.links.of(session.route)?.takeIf { it.ready } ?: return conn.reply(UNAVAILABLE)
        if (relay.notifications.notify(holder, session, msg)) conn.reply(ACCEPTED) else conn.reply(UNAVAILABLE)
    }

    private fun open(conn: HttpConn, session: Session?) {
        if (session == null) return conn.reply(NOT_FOUND, Rpc.error(JsonNull, "no such session"))
        session.stream?.takeIf { it !== conn }?.close()
        session.stream = conn
        conn.streamOf = session.id
        conn.onGone = { if (session.stream === conn) session.stream = null }
        conn.stream()
    }

    private fun end(conn: HttpConn, session: Session?) {
        session?.let {
            relay.retire(it, SESSION_ENDED)
            it.stream?.let { stream ->
                it.stream = null
                stream.streamOf = null
                stream.close()
            }
            sessions.remove(it.id)
            save()
        }
        conn.reply(OK)
    }
}

private const val PREFIX = "/mcp/"
private const val DRAINING = "this MCP target is paused for a safe replacement drain"
private const val SHORT = 8
private const val KEEPALIVE = 25_000L
private const val RELAY = "relay"
private const val FRONT_STOPPED =
    "the MCP hub front stopped before this call was answered; whether the tool ran is unknown and it was not replayed"
private const val SESSION_ENDED = "the MCP session ended before it answered the server request"
private const val SESSION_EXPIRED = "the MCP session expired before it answered the server request"
