package splice.hub.replace

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.hub.handshake.HolderDrain
import splice.hub.handshake.OWNER_CLAIM
import splice.hub.http.JsonText
import splice.hub.http.NOT_FOUND
import splice.hub.http.OK
import splice.hub.http.Rpc
import splice.hub.http.UNAVAILABLE
import splice.hub.io.Clock
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.Timers

internal class RouteReplacements(
    private val known: Map<RouteKey, Route>,
    private val daemon: Daemon,
    private val timers: Timers,
    private val clock: Clock,
) {
    private val candidateReplies = CandidateReplyParser()
    private val exitPolls = HashSet<Pair<String, String>>()

    /** Starts the candidate that the daemon derived from its current canonical configured server state. */
    fun start(
        route: Route,
        oldSocket: String,
        oldGeneration: String,
        then: (ReplacementCandidate?, String?) -> Unit,
    ) {
        val extra = buildJsonObject {
            put(OLD_SOCKET, oldSocket)
            put(OLD_GENERATION, oldGeneration)
        }
        ask(route, REPLACEMENT_START, clock.now() + START_BUDGET, extra) { status, reply ->
            val result = candidateReplies.parse(status, reply, oldSocket)
            then(result.value, result.refusal)
        }
    }

    /** Revalidates all aliases and launches still held by [oldSocket] before any front route can move. */
    fun commit(
        route: Route,
        oldSocket: String,
        oldGeneration: String,
        candidate: ReplacementCandidate,
        then: (String?) -> Unit,
    ) {
        ask(
            route,
            REPLACEMENT_COMMIT,
            clock.now() + START_BUDGET,
            body(oldSocket, oldGeneration, candidate),
        ) { status, reply ->
            completion(status, reply, "the candidate no longer matches the canonical replacement", then)
        }
    }

    /** Computes the exact route patches moving off the old generation without mutating live routes before commit. */
    fun planReplace(
        route: Route,
        oldSocket: String,
        oldGeneration: String,
        candidate: ReplacementCandidate,
    ): Map<RouteKey, RoutePatch>? {
        if (!matches(route, oldSocket, oldGeneration, candidate)) return null
        if (known.values.any { held -> differentGeneration(held, oldSocket, oldGeneration) }) return null
        val patch = RoutePatch(candidate.socket, candidate.generation, null)
        return known.values
            .filter { held -> held.socket == oldSocket && held.generation == oldGeneration }
            .associate { held -> held.key() to patch }
    }

    /** Computes exact rollback patches for only the route keys this replacement moved, without mutating live routes. */
    fun planRestore(
        moved: Set<RouteKey>,
        oldSocket: String,
        oldGeneration: String,
        candidate: ReplacementCandidate,
    ): Map<RouteKey, RoutePatch>? {
        val affected = moved.map { known[it] ?: return null }
        val unrelated = affected.any { held ->
            noLongerCandidate(held, candidate) && (held.socket != oldSocket || held.generation != oldGeneration)
        }
        if (unrelated) return null
        val patch = RoutePatch(oldSocket, oldGeneration, null)
        return affected.associate { held -> held.key() to patch }
    }

    fun retire(
        route: Route,
        drain: HolderDrain,
        candidate: ReplacementCandidate,
        then: (String?) -> Unit,
    ) {
        ask(
            route,
            REPLACEMENT_RETIRE,
            clock.now() + START_BUDGET,
            claimedBody(drain, candidate),
        ) { status, reply ->
            completion(status, reply, "the daemon did not retire the exact old holder", then)
        }
    }

    fun rollback(
        route: Route,
        drain: HolderDrain,
        candidate: ReplacementCandidate,
        then: (String?) -> Unit,
    ) {
        ask(
            route,
            REPLACEMENT_ROLLBACK,
            clock.now() + START_BUDGET,
            claimedBody(drain, candidate),
        ) { status, reply ->
            completion(status, reply, "the daemon could not confirm safe replacement rollback", then)
        }
    }

    /** Repeats one ownership check chain until the daemon confirms this exact holder generation exited. */
    fun confirmExit(socket: String, generation: String, pending: () -> Boolean, then: () -> Unit) {
        if (!pending() || !exitPolls.add(socket to generation)) return
        val body = Rpc.encode(
            buildJsonObject {
                put(SOCKET, socket)
                put(GENERATION, generation)
            },
        )
        daemon.call(REPLACEMENT_EXIT, body) { status, _ ->
            if (status in OK..NO_CONTENT) {
                exitPolls.remove(socket to generation)
                then()
            } else {
                timers.at(clock.now() + EXIT_RETRY) {
                    exitPolls.remove(socket to generation)
                    confirmExit(socket, generation, pending, then)
                }
            }
        }
    }

    private fun matches(
        route: Route,
        oldSocket: String,
        oldGeneration: String,
        candidate: ReplacementCandidate,
    ): Boolean = route.socket == oldSocket && route.generation == oldGeneration && route.shared == candidate.shared

    private fun differentGeneration(route: Route, oldSocket: String, oldGeneration: String): Boolean =
        route.socket == oldSocket && route.generation != oldGeneration

    private fun noLongerCandidate(route: Route, candidate: ReplacementCandidate): Boolean =
        route.socket != candidate.socket || route.generation != candidate.generation

    private fun completion(status: Int, reply: String, fallback: String, then: (String?) -> Unit) {
        if (status in OK..NO_CONTENT) {
            then(null)
        } else {
            then(Rpc.daemonWords(reply) ?: fallback)
        }
    }

    private fun claimedBody(drain: HolderDrain, candidate: ReplacementCandidate): JsonObject = buildJsonObject {
        body(drain.socket, drain.generation, candidate).forEach { (key, value) -> put(key, value) }
        drain.ownerClaim?.let { put(OWNER_CLAIM, it) }
    }

    private fun body(oldSocket: String, oldGeneration: String, candidate: ReplacementCandidate): JsonObject =
        buildJsonObject {
            put(OLD_SOCKET, oldSocket)
            put(OLD_GENERATION, oldGeneration)
            put(CANDIDATE_SOCKET, candidate.socket)
            put(CANDIDATE_TUPLE, candidate.tuple)
            put(CANDIDATE_GENERATION, candidate.generation)
        }

    private fun ask(
        route: Route,
        path: String,
        until: Long,
        extra: JsonObject,
        then: (Int, String) -> Unit,
    ) {
        val body = buildJsonObject {
            put(SERVER, route.server)
            put(LAUNCH, route.launch)
            extra.forEach { (key, value) -> put(key, value) }
        }
        daemon.call(path, Rpc.encode(body)) { status, text ->
            val unreachable = status == 0 || status == UNAVAILABLE
            val retryable = unreachable && path != REPLACEMENT_RETIRE
            if (retryable && clock.now() < until) {
                timers.at(clock.now() + RETRY) { ask(route, path, until, extra, then) }
            } else {
                then(status, text)
            }
        }
    }
}

private class CandidateReplyParser {
    fun parse(status: Int, body: String, oldSocket: String): CandidateReply =
        if (status == OK) {
            configured(body, oldSocket)
        } else {
            CandidateReply(null, refusal(status, body))
        }

    private fun configured(body: String, oldSocket: String): CandidateReply {
        val candidate = record(body).candidate()
        return when {
            candidate == null -> CandidateReply(
                null,
                "the daemon did not return a complete canonical replacement generation",
            )
            candidate.socket == oldSocket -> CandidateReply(
                null,
                "the canonical replacement resolves to the old holder socket",
            )
            else -> CandidateReply(candidate, null)
        }
    }

    private fun refusal(status: Int, body: String): String =
        if (status == NOT_FOUND) {
            "the running daemon has no replacement API; install the source support before retrying"
        } else {
            Rpc.daemonWords(body) ?: "the daemon did not start a replacement"
        }

    private fun record(body: String): CandidateRecord {
        val parsed = JsonText.objectOrNull(body)
        return CandidateRecord(
            Rpc.str(parsed, SOCKET),
            Rpc.str(parsed, TUPLE),
            Rpc.str(parsed, GENERATION),
            Rpc.bool(parsed, SHARED),
        )
    }
}

private data class CandidateReply(
    val value: ReplacementCandidate?,
    val refusal: String?,
)

private data class CandidateRecord(
    val socket: String?,
    val tuple: String?,
    val generation: String?,
    val shared: Boolean?,
) {
    fun candidate(): ReplacementCandidate? = if (complete()) {
        ReplacementCandidate(
            requireNotNull(socket),
            requireNotNull(tuple),
            requireNotNull(generation),
            requireNotNull(shared),
        )
    } else {
        null
    }

    private fun complete(): Boolean {
        val identity = socket != null && tuple != null
        return identity && generation != null && shared != null
    }
}
