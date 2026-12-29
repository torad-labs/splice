// MCP session inspection and lifecycle tools (`read_peer_session`, `stop_peer_session`, `resume_peer_session`)
// backed by SeatdPeerBridge with strict PeerStore.mayReach scope enforcement.
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSnapshot

internal class PeerMcpSessionTools(private val parts: PeerParts) {
    private val store = parts.store

    public suspend fun read(principal: PeerPrincipal, arguments: JsonObject): PeerAnswer =
        when (val prepared = prepare(principal, arguments, allowStopped = false)) {
            is SessionTarget.Denied -> prepared.answer
            is SessionTarget.Ready -> executeRead(prepared, arguments)
        }

    public suspend fun stop(principal: PeerPrincipal, arguments: JsonObject): PeerAnswer =
        when (val prepared = prepare(principal, arguments, allowStopped = true)) {
            is SessionTarget.Denied -> prepared.answer
            is SessionTarget.Ready -> executeStop(prepared)
        }

    public suspend fun resume(principal: PeerPrincipal, arguments: JsonObject): PeerAnswer =
        when (val prepared = prepare(principal, arguments, allowStopped = true)) {
            is SessionTarget.Denied -> prepared.answer
            is SessionTarget.Ready -> executeResume(prepared, arguments)
        }

    private suspend fun executeRead(ready: SessionTarget.Ready, arguments: JsonObject): PeerAnswer {
        val since = JsonScalars.str(arguments, "since")?.trim()?.takeIf(String::isNotEmpty)
        val capture = (arguments["capture"] as? JsonPrimitive)?.booleanOrNull == true
        val lines = JsonScalars.long(arguments, "lines")?.takeIf { it > 0L }?.toInt()
        val statusOnly = (arguments["statusOnly"] as? JsonPrimitive)?.booleanOrNull == true
        val result = ready.listed.bridge.readSession(ready.seatName, since, capture, lines, statusOnly)
        return if (result.ok && result.body != null) {
            PeerReplies.ok(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("to", ready.to)
                    put("coordination", PEER_GUIDE)
                    ready.peer?.name?.let { put("peerId", it) }
                    result.body.forEach { (k, v) -> put(k, v) }
                },
            )
        } else {
            PeerReplies.unavailable(HttpStatusCode.BadGateway, result.error ?: "could not read seat session")
        }
    }

    private suspend fun executeStop(ready: SessionTarget.Ready): PeerAnswer {
        if (isSelf(ready.snap, ready.caller, ready)) {
            return PeerReplies.refuse(HttpStatusCode.Conflict, "the target is this peer itself")
        }
        val stopped = ready.listed.bridge.stopSeat(ready.seatName)
        if (!stopped.ok) {
            return PeerReplies.unavailable(HttpStatusCode.BadGateway, stopped.error ?: "could not stop seat session")
        }
        // The stop takes a while: a peer registered under the name, or moved to another seat, since then stays.
        val retiredName = ready.peer?.name?.takeIf { name ->
            store.revoke(name) { now -> samePeerAndSeat(name, ready.listed.held, now) }
        }
        if (retiredName != null) {
            parts.helpers?.stop(retiredName)
            parts.log("[peers] stopped seat '${LogSafe.str(ready.seatName)}' and retired ${LogSafe.str(retiredName)}\n")
        }
        return PeerReplies.ok(
            HttpStatusCode.OK,
            buildJsonObject {
                put("stopped", ready.seatName)
                retiredName?.let { put("retired", it) }
                stopped.body?.let { put("result", it) }
            },
        )
    }

    private fun samePeerAndSeat(name: String, held: PeerSnapshot, now: PeerSnapshot): Boolean =
        now.peers[name]?.sessionId == held.peers[name]?.sessionId &&
            now.nativeOwners[name] == held.nativeOwners[name] &&
            now.labels[name]?.seat == held.labels[name]?.seat

    private suspend fun executeResume(ready: SessionTarget.Ready, arguments: JsonObject): PeerAnswer {
        val session = JsonScalars.str(arguments, "session")?.trim()?.takeIf(String::isNotEmpty)
        val resumed = ready.listed.bridge.resumeSeat(ready.seatName, session)
        return if (resumed.ok) {
            PeerReplies.ok(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("resumed", ready.seatName)
                    session?.let { put("session", it) }
                    resumed.body?.let { put("result", it) }
                },
            )
        } else {
            PeerReplies.unavailable(HttpStatusCode.BadGateway, resumed.error ?: "could not resume seat session")
        }
    }

    private suspend fun prepare(
        principal: PeerPrincipal,
        arguments: JsonObject,
        allowStopped: Boolean,
    ): SessionTarget {
        val to = JsonScalars.str(arguments, "to")?.trim()?.takeIf(String::isNotEmpty)
        // Listing the seats takes a while, so the caller, its sendTo and the target are read after it.
        val seats = parts.seatd?.listSeats().orEmpty()
        val held = store.snapshot
        val listed = parts.seatd?.let { ListedSeats(it, seats, held) }
        val snap = parts.directory.routing(held)
        val caller = snap.resolve(principal)
        return when {
            caller == null -> SessionTarget.Denied(PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized"))
            to == null -> SessionTarget.Denied(
                PeerReplies.refuse(HttpStatusCode.BadRequest, "argument 'to' is required"),
            )
            listed == null -> SessionTarget.Denied(
                PeerReplies.unavailable(HttpStatusCode.ServiceUnavailable, "seatd bridge is not available"),
            )
            else -> resolveTarget(snap, caller, to, listed, allowStopped)
        }
    }

    private fun resolveTarget(
        snap: PeerSnapshot,
        caller: PeerConfig,
        to: String,
        listed: ListedSeats,
        allowStopped: Boolean,
    ): SessionTarget {
        val peer = HarnessPeerDrivers.PeerSeatTargets.findPeer(snap, to)
        val seat = lookupSeat(snap, listed, to, peer, allowStopped)
        val seatName = resolveSeatName(snap, to, peer, seat, allowStopped)
        val aliases = targetAliases(snap, to, peer, seat, seatName)
        val reachable = store.mayReach(caller, peer?.name ?: seatName, peer?.sessionId ?: seat?.hostSession, aliases)
        return when {
            !reachable -> SessionTarget.Denied(
                PeerReplies.refuse(HttpStatusCode.Forbidden, "the target is outside this peer's sendTo"),
            )
            seatName == null -> SessionTarget.Denied(
                PeerReplies.unavailable(HttpStatusCode.NotFound, "no seatd seat found for target '$to'"),
            )
            else -> SessionTarget.Ready(snap, caller, to, listed, seatName, peer, seat)
        }
    }

    private fun resolveSeatName(
        snap: PeerSnapshot,
        to: String,
        peer: PeerConfig?,
        seat: SeatdSeat?,
        allowStopped: Boolean,
    ): String? {
        val labelSeat = peer?.let { snap.labels[it.name]?.seat }
        return seat?.seat ?: labelSeat ?: to.takeIf { allowStopped && peer == null }
    }

    private fun lookupSeat(
        snap: PeerSnapshot,
        listed: ListedSeats,
        to: String,
        peer: PeerConfig?,
        allowStopped: Boolean,
    ): SeatdSeat? {
        val label = peer?.let { snap.labels[it.name] }
        val ownerPid = peer?.let { snap.nativeOwners[it.name]?.pid }
        val live = listed.bridge.matchSeat(listed.seats, to, ownerPid, peer?.sessionId, label?.seat)
        if (live != null || !allowStopped) return live
        return listed.seats.firstOrNull { it.seat == to || it.seat == label?.seat || it.hostSession == to }
    }

    private fun targetAliases(
        snap: PeerSnapshot,
        to: String,
        peer: PeerConfig?,
        seat: SeatdSeat?,
        seatName: String?,
    ): List<String> {
        val label = peer?.let { snap.labels[it.name] }
        return listOfNotNull(
            seatName,
            seat?.hostSession,
            seat?.pid?.let { "cc-$it" },
            label?.displayName,
            label?.seat,
            to,
        )
    }

    private fun isSelf(snap: PeerSnapshot, caller: PeerConfig, target: SessionTarget.Ready): Boolean {
        val callerPid = snap.nativeOwners[caller.name]?.pid
        val callerSeat = snap.labels[caller.name]?.seat
        val samePeer = target.peer?.name == caller.name
        val samePid = callerPid != null && target.seat?.pid == callerPid
        val sameSeat = callerSeat != null && target.seatName == callerSeat
        return samePeer || samePid || sameSeat
    }

    /** The seats as `seatd` had them when it was asked, the bridge to act on one, and the registrations the target was
     *  found in: as the store [held] them, since routing may put a Desktop parent in the owner's place. */
    private data class ListedSeats(val bridge: SeatdPeerBridge, val seats: List<SeatdSeat>, val held: PeerSnapshot)

    private sealed class SessionTarget {
        data class Ready(
            val snap: PeerSnapshot,
            val caller: PeerConfig,
            val to: String,
            val listed: ListedSeats,
            val seatName: String,
            val peer: PeerConfig?,
            val seat: SeatdSeat?,
        ) : SessionTarget()

        data class Denied(val answer: PeerAnswer) : SessionTarget()
    }
}
