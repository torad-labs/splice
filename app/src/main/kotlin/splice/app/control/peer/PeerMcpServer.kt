package splice.app.control.peer

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.peer.owner.PeerOwnerRetirement
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSnapshot

internal class PeerMcpServer(
    private val parts: PeerParts,
    private val sends: PeerSendRoute,
    private val self: PeerSelfRoutes,
    private val sessions: PeerMcpSessionTools,
    private val retirement: PeerOwnerRetirement,
    private val principal: PeerPrincipal,
) : InProcessMcpServer {
    override fun tools(): JsonArray = PeerMcpWire.tools

    override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject =
        when (tool) {
            "list_peers" -> result(list(), false)
            "send_peer_message" -> result(sends.sendAnswer(principal, arguments))
            "peer_status" -> result(self.status(principal, JsonScalars.str(arguments, "msgId").orEmpty()))
            "read_peer_session" -> result(sessions.read(principal, arguments))
            "stop_peer_session" -> result(sessions.stop(principal, arguments))
            "resume_peer_session" -> result(sessions.resume(principal, arguments))
            else -> result(PeerReplies.refuse(HttpStatusCode.BadRequest, "unknown peer tool '$tool'"))
        }

    override fun resources(): JsonArray = JsonArray(emptyList())

    override fun read(uri: String): JsonArray? = null

    private suspend fun list(): JsonObject {
        retirement.sweep().forEach { retired -> parts.helpers?.stop(retired) }
        val snap = parts.store.snapshot
        val caller = snap.resolve(principal)
        val callerSeat = snap.labels[principal.name]?.seat
        val entries = caller?.let { collectPeers(snap, it, callerSeat) }.orEmpty()
        return buildJsonObject {
            put("self", principal.name)
            callerSeat?.let { put("selfSeat", it) }
            put("peers", JsonArray(entries))
        }
    }

    private suspend fun collectPeers(
        snap: PeerSnapshot,
        caller: PeerConfig,
        callerSeat: String?,
    ): List<JsonObject> {
        val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }.orEmpty()
        val records = parts.registry.read()
        val matchedSeats = mutableSetOf<String>()
        val registered = snap.peers.values.sortedBy { it.name }.mapNotNull { peer ->
            val seat = matchSeat(snap, peer, liveSeats)
            seat?.let { matchedSeats += it.seat }
            val allowed = peer.name != caller.name && isReachableRegistered(snap, caller, peer, seat)
            registeredEntry(snap, peer, seat).takeIf { allowed }
        }
        val callerPid = snap.nativeOwners[principal.name]?.pid
        val discovered = liveSeats
            .filterNot { it.seat in matchedSeats || isSelfSeat(it, callerPid, callerSeat) }
            .filter { isReachableSeat(caller, it) }
            .map { seat ->
                val socket = HarnessPeerDrivers.PeerSeatTargets.registryRecordFor(records, seat)
                    ?.process?.messagingSocketPath
                PeerMcpWire.seatEntry(seat, socket)
            }
        return registered + discovered
    }

    private fun isSelfSeat(seat: SeatdSeat, callerPid: Long?, callerSeat: String?): Boolean =
        (callerPid != null && seat.pid == callerPid) || (callerSeat != null && seat.seat == callerSeat)

    private fun matchSeat(snap: PeerSnapshot, peer: PeerConfig, liveSeats: List<SeatdSeat>): SeatdSeat? {
        if (liveSeats.isEmpty()) return null
        val label = snap.labels[peer.name]
        val ownerPid = snap.nativeOwners[peer.name]?.pid
        return parts.seatd?.matchSeat(liveSeats, peer.name, ownerPid, peer.sessionId, label?.seat)
    }

    private fun isReachableRegistered(
        snap: PeerSnapshot,
        caller: PeerConfig,
        peer: PeerConfig,
        seat: SeatdSeat?,
    ): Boolean {
        val label = snap.labels[peer.name]
        val aliases = listOfNotNull(seat?.seat, seat?.hostSession, label?.seat, label?.displayName)
        return parts.store.mayReach(caller, peer.name, peer.sessionId, aliases)
    }

    private fun isReachableSeat(caller: PeerConfig, seat: SeatdSeat): Boolean {
        val aliases = listOfNotNull(seat.seat, seat.hostSession, seat.pid?.let { "cc-$it" })
        return parts.store.mayReach(caller, seat.seat, seat.hostSession, aliases)
    }

    private fun registeredEntry(snap: PeerSnapshot, peer: PeerConfig, seat: SeatdSeat?): JsonObject {
        val label = snap.labels[peer.name]
        val transport = PeerMcpWire.transportOf(
            seat,
            isCodex = peer.name in snap.codexes,
            isNative = peer.name in snap.nativeInboxes,
        )
        return PeerMcpWire.registeredEntry(peer, label?.displayName, label?.seat, seat, transport)
    }

    private fun result(answer: PeerAnswer): JsonObject =
        result(answer.body, answer.status.value >= HttpStatus.BAD_REQUEST)

    private fun result(body: JsonObject, error: Boolean): JsonObject = buildJsonObject {
        put("isError", error)
        putJsonArray("content") {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", body.toString())
                },
            )
        }
    }
}
