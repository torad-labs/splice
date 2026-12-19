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
import splice.hub.io.Clock
import splice.hub.io.Ids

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
        sessions.values.forEach { it.stream?.push(": keepalive\n\n") }
        holders.links.touch(relay.busy)
        save()
        timers.at(clock.now() + KEEPALIVE) { keepAlive() }
    }

    private fun changed() {
        if (save()) replacements.finish()
    }
}

internal class HubReplacements(
    private val routes: Routes,
    private val holders: Holders,
    private val relay: Relay,
    private val timers: Timers,
    private val clock: Clock,
) {
    private val ownerPins = HubOwnerPins(routes, holders, ::reconcile)
    private val recoveryContext: ReplacementRecoveryContext =
        ReplacementRecoveryContext(routes, holders, relay, timers, clock)
    private val replay: ReplacementReplay = ReplacementReplay(
        routes,
        holders,
        relay,
        { timers.at(clock.now() + CANDIDATE_REPLAY_RETRY) { recovery.reconcile() } },
        { route -> recovery.retry(route) },
        { route -> completed(route, holders.replacements.completions::rolledBack) },
    )
    private val recovery: ReplacementRecovery = ReplacementRecovery(
        recoveryContext,
        replay,
        ownerPins::ready,
        ::replayRetirement,
    )

    fun pause(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        ownerPins.pause(route, done)
    }

    fun replace(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        val candidateReady = holders.replacements.candidates.ready(route).isNotEmpty()
        val retirementPending = holders.replacements.retirements.pending(route) != null
        if (candidateReady || retirementPending) {
            done(null)
            return
        }
        val drain = holders.replacements.candidates.drain(server, launch)?.takeIf(ownerPins::ready)
            ?: return done("this target has no owner-confirmed replacement drain")
        val oldSocket = drain.socket
        val oldGeneration = drain.generation
        routes.replacements.start(route, oldSocket, oldGeneration) { candidate, failure ->
            if (failure != null || candidate == null) {
                val words = failure ?: "the daemon returned no candidate"
                holders.replacements.candidates.candidateBlocked(route, words)
                return@start done(words)
            }
            done(
                holders.replacements.candidates.startCandidate(
                    route,
                    candidate,
                    holders.links::connectCandidate,
                ),
            )
        }
    }

    fun resume(server: String, launch: String, done: (String?) -> Unit) {
        val route = routes.byKey(RouteKey(server, launch))
            ?: return done("no retained route for $server and launch '$launch'")
        ownerPins.resume(route, done)
    }

    fun status(server: String, launch: String): JsonObject? {
        val drain = holders.replacements.candidates.drain(server, launch) ?: return null
        return holders.replacements.views.status(
            server,
            launch,
            relay.inFlight(drain.socket),
            relay.attachedClients(server, launch),
        )
    }

    fun finish() {
        ownerPins.maintain(holders.replacements.all())
        cutOverReadyCandidates()
        retireOldCandidates()
        rollBackLostCandidates()
        reconcileUnknownRetirements()
        holders.prune()
    }

    fun reconcile() {
        recovery.reconcile()
        finish()
    }

    private fun replayRetirement(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        val holder = holders.remember(drain.socket)
        val quiet = relay.inFlight(drain.socket) == 0 && holder.link?.hasPendingOutput() != true
        if (!quiet || !fenceForRetirement(route, drain)) {
            timers.at(clock.now() + RETIRE_RETRY) { retryRetirement(route) }
            return
        }
        routes.replacements.retire(route, drain, candidate) { failure ->
            if (failure == null) {
                completed(route, holders.replacements.completions::retired)
            } else {
                holders.replacements.retirements.blocked(route, failure)
                timers.at(clock.now() + RETIRE_RETRY) { retryRetirement(route) }
            }
        }
    }

    private fun fenceForRetirement(route: Route, drain: HolderDrain): Boolean =
        when (holders.replacements.fence(drain)) {
            CheckpointOutcome.COMMITTED -> true
            CheckpointOutcome.NOT_COMMITTED -> {
                holders.replacements.retirements.blocked(
                    route,
                    "the front could not durably close old-holder admission",
                )
                false
            }
            CheckpointOutcome.UNKNOWN -> {
                holders.replacements.retirements.blocked(
                    route,
                    "closing old-holder admission had an unknown checkpoint outcome",
                )
                false
            }
        }

    /** A claimed retirement stays with its owner even after the front can no longer reach its candidate. */
    private fun retryRetirement(route: Route) {
        val drain = holders.replacements.candidates.drain(route.server, route.launch)
            ?.takeIf { relay.inFlight(it.socket) == 0 } ?: return
        val claimed = if (drain.phase == ReplacementPhase.RETIRING) {
            drain
        } else {
            holders.replacements.retirements.retry(route) ?: return
        }
        val candidate = claimed.candidate ?: return
        replayRetirement(route, claimed, candidate)
    }

    private fun completed(route: Route, complete: (Route) -> CheckpointOutcome) {
        when (complete(route)) {
            CheckpointOutcome.COMMITTED -> holders.prune()
            CheckpointOutcome.NOT_COMMITTED,
            CheckpointOutcome.UNKNOWN,
            -> timers.at(clock.now() + RETIRE_RETRY) { completed(route, complete) }
        }
    }

    private fun cutOverReadyCandidates() {
        holders.replacements.candidates.ready().forEach { drain ->
            if (!ownerPins.ready(drain)) return@forEach
            val route = routes.byKey(drain.key()) ?: return@forEach
            val candidate = drain.candidate ?: return@forEach
            if (!holders.replacements.candidateLive(candidate) || relay.inFlight(drain.socket) != 0) return@forEach
            val claimed = holders.replacements.candidates.claimCandidate(route) ?: return@forEach
            replay.commit(route, drain, claimed)
        }
    }

    private fun retireOldCandidates() {
        holders.replacements.retirements.candidates().forEach { drain ->
            if (!ownerPins.ready(drain)) return@forEach
            val route = routes.byKey(drain.key()) ?: return@forEach
            val candidate = drain.candidate ?: return@forEach
            if (relay.inFlight(drain.socket) != 0) return@forEach
            val claimed = holders.replacements.retirements.claim(route, holders.replacements::candidateLive)
                ?: return@forEach
            replayRetirement(route, claimed, candidate)
        }
    }

    /** An unknown retirement is reconciled through the durable owner, never converted into candidate rollback. */
    private fun reconcileUnknownRetirements() {
        holders.replacements.retirements.unknowns().forEach { drain ->
            routes.byKey(drain.key())?.let(::retryRetirement)
        }
    }

    private fun rollBackLostCandidates() {
        holders.replacements.retirements.rollbacks().forEach { drain ->
            val route = routes.byKey(drain.key()) ?: return@forEach
            val claimed = holders.replacements.retirements.claimRollback(route)
            if (claimed == null) {
                holders.replacements.retirements.rollbackUnknown(
                    route,
                    "the routed replacement has no exact moved-route record",
                )
                recovery.retry(route)
                return@forEach
            }
            claimed.candidate?.let { replay.rollback(route, claimed, it) }
        }
    }
}

private data class ReplacementRecoveryContext(
    val routes: Routes,
    val holders: Holders,
    val relay: Relay,
    val timers: Timers,
    val clock: Clock,
)

/** Restores a paused replacement only after the daemon-named candidate generation reconnects. */
private class ReplacementRecovery(
    private val context: ReplacementRecoveryContext,
    private val replay: ReplacementReplay,
    private val pinned: (HolderDrain) -> Boolean,
    private val replayRetirement: (Route, HolderDrain, ReplacementCandidate) -> Unit,
) {
    fun reconcile() = context.holders.replacements.all().forEach(::recover)

    fun retry(route: Route) {
        context.timers.at(context.clock.now() + CANDIDATE_REPLAY_RETRY) {
            context.routes.byKey(route.key())?.let { reconcile() }
        }
    }

    private fun recover(drain: HolderDrain) {
        val route = context.routes.byKey(drain.key()) ?: return
        reconcileOld(drain)
        val candidate = drain.candidate ?: return
        when (drain.phase) {
            ReplacementPhase.ROLLING_BACK -> {
                context.holders.replacements.retirements.rollbackUnknown(
                    route,
                    "the replacement rollback outcome needs its candidate's exact exit",
                )
                confirmCandidateExit(candidate)
            }
            ReplacementPhase.ROLLBACK_UNKNOWN -> confirmCandidateExit(candidate)
            ReplacementPhase.RETIRING,
            ReplacementPhase.RETIRE_BLOCKED,
            ReplacementPhase.RETIRE_UNKNOWN,
            -> replayRetirement(route, drain, candidate)
            ReplacementPhase.PAUSED,
            ReplacementPhase.CANDIDATE_STARTING,
            ReplacementPhase.CANDIDATE_READY,
            ReplacementPhase.CANDIDATE_BLOCKED,
            ReplacementPhase.COMMITTING,
            ReplacementPhase.ROUTED,
            ReplacementPhase.ROLLBACK_PENDING,
            ReplacementPhase.OLD_HOLDER_LOST,
            ReplacementPhase.UNPINNING,
            -> recoverPinned(route, drain, candidate)
        }
    }

    private fun confirmCandidateExit(candidate: ReplacementCandidate) {
        context.routes.replacements.confirmExit(candidate.socket, candidate.generation, { true }) {
            context.holders.replacements.retirements.oldExited(candidate.socket, candidate.generation)
        }
    }

    private fun reconcileOld(drain: HolderDrain) {
        val holder = context.holders.remember(drain.socket)
        context.routes.replacements.confirmExit(
            drain.socket,
            drain.generation,
            {
                context.holders.links.reconnect(holder, drain.generation)
                true
            },
        ) {
            context.relay.exited(holder, drain.generation)
            context.holders.replacements.retirements.oldExited(drain.socket, drain.generation)
        }
    }

    private fun recoverPinned(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        if (!pinned(drain)) return
        if (drain.phase.reconnectsOnRecovery && !connected(candidate, drain.phase)) return
        dispatch(route, drain, candidate)
    }

    private fun dispatch(route: Route, drain: HolderDrain, candidate: ReplacementCandidate) {
        when (drain.phase) {
            ReplacementPhase.COMMITTING -> replay.commit(route, drain, candidate)
            ReplacementPhase.RETIRING,
            ReplacementPhase.RETIRE_BLOCKED,
            -> replayRetirement(route, drain, candidate)
            ReplacementPhase.ROLLING_BACK -> context.holders.replacements.retirements.rollbackUnknown(
                route,
                "the replacement rollback outcome needs its candidate's exact exit",
            )
            ReplacementPhase.PAUSED,
            ReplacementPhase.CANDIDATE_STARTING,
            ReplacementPhase.CANDIDATE_READY,
            ReplacementPhase.CANDIDATE_BLOCKED,
            ReplacementPhase.ROUTED,
            ReplacementPhase.ROLLBACK_PENDING,
            ReplacementPhase.RETIRE_UNKNOWN,
            ReplacementPhase.ROLLBACK_UNKNOWN,
            ReplacementPhase.OLD_HOLDER_LOST,
            ReplacementPhase.UNPINNING,
            -> Unit
        }
    }

    private fun connected(candidate: ReplacementCandidate, phase: ReplacementPhase): Boolean {
        val connected = context.holders.replacements.reconnectCandidate(
            candidate,
            context.holders.links::connectCandidate,
        )
        if (connected) return true
        if (phase.replaysAfterReconnect) context.timers.at(context.clock.now() + CANDIDATE_REPLAY_RETRY, ::reconcile)
        return false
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
        dispatch(conn, bound, msg)
    }

    private fun dispatch(conn: HttpConn, session: Session, msg: JsonObject) {
        val method = Rpc.str(msg, Rpc.METHOD)
        val id = msg[Rpc.ID]
        when {
            method != null && id != null -> request(conn, session, msg, method, id)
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

    private fun request(conn: HttpConn, session: Session, msg: JsonObject, method: String, id: JsonElement) {
        if (answeredImmediately(conn, session.route, method, id)) return
        routes.resolve(session.route) { unresolved ->
            if (unresolved == null) {
                callResolved(conn, session, msg, id)
            } else {
                conn.reply(OK, Rpc.error(id, unresolved))
            }
        }
    }

    private fun answeredImmediately(conn: HttpConn, route: Route, method: String, id: JsonElement): Boolean {
        val paused = holders.replacements.admissions.paused(route)
        val cold = method == Rpc.TOOLS_LIST && holders.links.of(route)?.ready != true
        val kept = if (cold) files.listing(route.listing) else null
        when {
            method == "ping" -> conn.reply(OK, Rpc.result(id, JsonObject(emptyMap())))
            paused -> conn.reply(UNAVAILABLE, Rpc.error(id, DRAINING))
            kept != null -> conn.reply(OK, Rpc.result(id, kept))
        }
        return method == "ping" || paused || kept != null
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
private const val RETIRE_RETRY = 250L
private const val CANDIDATE_REPLAY_RETRY = 250L
private const val RELAY = "relay"
private const val SESSION_ENDED = "the MCP session ended before it answered the server request"
private const val SESSION_EXPIRED = "the MCP session expired before it answered the server request"
