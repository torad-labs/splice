// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): list_peers also names the sessions on this
// machine's owner's other machines the caller's sendTo reaches, as ordinary entries (TailnetPeerRows).
package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peerhost.owner.PeerOwnerRetirement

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
            "post_peer_update" -> result(self.progress.post(principal, arguments))
            "read_peer_updates" -> result(self.progress.read(principal, JsonScalars.str(arguments, "task")))
            "peer_status" -> result(self.status(principal, JsonScalars.str(arguments, "msgId").orEmpty()))
            else -> sessionCall(tool, arguments)
        }

    private suspend fun sessionCall(tool: String, arguments: JsonObject): JsonObject =
        when (tool) {
            "read_peer_session" -> result(sessions.read(principal, arguments))
            "stop_peer_session" -> result(sessions.stop(principal, arguments))
            "resume_peer_session" -> result(sessions.resume(principal, arguments))
            else -> result(PeerReplies.refuse(HttpStatusCode.BadRequest, "unknown peer tool '$tool'"))
        }

    override fun resources(): JsonArray = JsonArray(emptyList())

    override fun read(uri: String): JsonArray? = null

    private suspend fun list(): JsonObject {
        retirement.sweep().forEach { retired -> parts.helpers?.stop(retired) }
        val snap = parts.routingSnapshot()
        val caller = snap.resolve(principal)
        val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }.orEmpty()
        val callerSeat = caller?.let { parts.registeredSeat(snap, it, liveSeats)?.seat }
            ?: snap.labels[principal.name]?.seat
        val entries = caller?.let { collectPeers(snap, it, callerSeat, liveSeats) }.orEmpty()
        return buildJsonObject {
            put("self", principal.name)
            put("coordination", PEER_GUIDE)
            callerSeat?.let { put("selfSeat", it) }
            put("peers", JsonArray(entries))
        }
    }

    private suspend fun collectPeers(
        snap: PeerSnapshot,
        caller: PeerConfig,
        callerSeat: String?,
        liveSeats: List<SeatdSeat>,
    ): List<JsonObject> {
        val records = parts.registry.read()
        val matchedSeats = mutableSetOf<String>()
        val registered = snap.peers.values.sortedBy { it.name }.mapNotNull { peer ->
            val seat = parts.registeredSeat(snap, peer, liveSeats)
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
        val rows = sends.rows
        val remote = rows.listed(rows.localNames(liveSeats.map { it.seat }))
            .filter { listed ->
                val peer = listed.peer
                val aliases = listOfNotNull(peer.name, peer.address, peer.seat, peer.displayName)
                parts.store.mayReach(caller, listed.label, null, aliases)
            }
            .map(rows::toolRow)
        return registered + discovered + remote
    }

    private fun isSelfSeat(seat: SeatdSeat, callerPid: Long?, callerSeat: String?): Boolean =
        (callerPid != null && seat.pid == callerPid) || (callerSeat != null && seat.seat == callerSeat)

    private fun isReachableRegistered(
        snap: PeerSnapshot,
        caller: PeerConfig,
        peer: PeerConfig,
        seat: SeatdSeat?,
    ): Boolean {
        val label = snap.labels[peer.name]
        val aliases = listOfNotNull(
            seat?.seat,
            seat?.hostSession,
            seat?.pid?.takeIf { it == snap.nativeOwners[peer.name]?.pid }?.let { "cc-$it" },
            label?.seat,
            label?.displayName,
        )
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
