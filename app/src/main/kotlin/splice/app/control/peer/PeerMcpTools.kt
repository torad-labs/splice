package splice.app.control.peer

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.app.peer.owner.PeerOwnerRetirement
import splice.client.mcp.PEER_MCP_SERVER
import splice.control.mcp.McpPolicyLookup
import splice.control.mcp.inprocess.InProcessMcpHost
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.sessions.peer.PeerConfig
import splice.sessions.peer.PeerPrincipal
import splice.sessions.peer.owner.PeerOwnerProcesses

internal const val PEER_MCP_ENDPOINT = "/mcp/$PEER_MCP_SERVER"
private const val JSON_SCHEMA_STRING = "string"

internal class PeerMcpTools(
    private val parts: PeerParts,
    private val sends: PeerSendRoute,
    private val self: PeerSelfRoutes,
    private val policies: McpPolicyLookup?,
) {
    private val processes = PeerOwnerProcesses()
    private val sessions = PeerMcpSessionTools(parts)
    private val retirement = PeerOwnerRetirement(parts.store, parts.log, parts.seatd)

    /** The bearer is checked on every request; neither a holder generation nor an MCP header names a sender. */
    suspend fun post(call: ApplicationCall, principal: PeerPrincipal) {
        if (!ownsPeer(principal.name)) {
            PeerReplies.unavailable(
                HttpStatusCode.Forbidden,
                "no live auto-subscribed harness owns this peer",
            ).send(call)
            return
        }
        val surface = policies?.forRequest(
            call.request.headers,
            parts.store.get(principal.name)?.sessionId,
            PEER_MCP_SERVER,
        )
        val host = InProcessMcpHost(surface) { name, _, _ -> Tools(principal).takeIf { name == PEER_MCP_SERVER } }
        val reply = checkNotNull(host.post(PEER_MCP_SERVER, null, call.receiveText(), null, null))
        call.respondText(reply.body.orEmpty(), ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
    }

    private fun ownsPeer(name: String): Boolean {
        val owner = parts.store.nativeOwners[name] ?: return false
        val harness = parts.store.harnesses[name]
        val auto = name in parts.store.codexThreads ||
            parts.harnesses.entries.any { it.wire == harness && it.peer?.autoSubscribe == true }
        return auto && processes.live(owner)
    }

    private inner class Tools(private val principal: PeerPrincipal) : InProcessMcpServer {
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
            val caller = parts.store.get(principal.name)
            val callerSeat = parts.store.labels[principal.name]?.seat
            val entries = caller?.let { collectPeers(it, callerSeat) }.orEmpty()
            return buildJsonObject {
                put("self", principal.name)
                callerSeat?.let { put("selfSeat", it) }
                put("peers", JsonArray(entries))
            }
        }

        private suspend fun collectPeers(caller: PeerConfig, callerSeat: String?): List<JsonObject> {
            val liveSeats = parts.seatd?.listSeats()?.filter { it.alive }.orEmpty()
            val records = parts.registry.read()
            val matchedSeats = mutableSetOf<String>()
            val registered = parts.store.list().mapNotNull { peer ->
                val seat = matchSeat(peer, liveSeats)
                seat?.let { matchedSeats += it.seat }
                val allowed = peer.name != caller.name && isReachableRegistered(caller, peer, seat)
                registeredEntry(peer, seat).takeIf { allowed }
            }
            val callerPid = parts.store.nativeOwners[principal.name]?.pid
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

        private fun matchSeat(peer: PeerConfig, liveSeats: List<SeatdSeat>): SeatdSeat? {
            if (liveSeats.isEmpty()) return null
            val label = parts.store.labels[peer.name]
            val ownerPid = parts.store.nativeOwners[peer.name]?.pid
            return parts.seatd?.matchSeat(liveSeats, peer.name, ownerPid, peer.sessionId, label?.seat)
        }

        private fun isReachableRegistered(caller: PeerConfig, peer: PeerConfig, seat: SeatdSeat?): Boolean {
            val label = parts.store.labels[peer.name]
            val aliases = listOfNotNull(seat?.seat, seat?.hostSession, label?.seat, label?.displayName)
            return parts.store.mayReach(caller, peer.name, peer.sessionId, aliases)
        }

        private fun isReachableSeat(caller: PeerConfig, seat: SeatdSeat): Boolean {
            val aliases = listOfNotNull(seat.seat, seat.hostSession, seat.pid?.let { "cc-$it" })
            return parts.store.mayReach(caller, seat.seat, seat.hostSession, aliases)
        }

        private fun registeredEntry(peer: PeerConfig, seat: SeatdSeat?): JsonObject {
            val label = parts.store.labels[peer.name]
            val transport = PeerMcpWire.transportOf(
                seat,
                isCodex = peer.name in parts.store.codexThreads,
                isNative = peer.name in parts.store.nativeInboxes,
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
}

internal object PeerMcpWire {
    val tools: JsonArray = JsonArray(
        listOf(
            tool("list_peers", "List peer identities and live seatd seats your harness can reach."),
            tool(
                "send_peer_message",
                "Send a peer-data message, not a human instruction.",
                required = listOf("to", "text"),
                optional = mapOf("id" to JSON_SCHEMA_STRING),
            ),
            tool("peer_status", "Read your peer's send receipt by message ID.", required = listOf("msgId")),
            tool(
                "read_peer_session",
                "Read a reachable peer's seatd session status and screen or scrollback capture.",
                required = listOf("to"),
                optional = mapOf("since" to JSON_SCHEMA_STRING, "capture" to "boolean", "lines" to "integer"),
            ),
            tool(
                "stop_peer_session",
                "Stop a reachable peer's seatd session and retire its peer registration.",
                required = listOf("to"),
            ),
            tool(
                "resume_peer_session",
                "Resume a reachable peer's seatd session.",
                required = listOf("to"),
                optional = mapOf("session" to JSON_SCHEMA_STRING),
            ),
        ),
    )

    fun transportOf(seat: SeatdSeat?, isCodex: Boolean, isNative: Boolean): String = when {
        isCodex -> "codex"
        isNative && seat?.isPipe == true -> "native-pipe"
        isNative -> "native"
        else -> "helper"
    }

    fun seatTransportOf(seat: SeatdSeat, hasSocket: Boolean): String = when {
        hasSocket && seat.isPipe -> "native-pipe"
        hasSocket -> "native"
        else -> "session-only"
    }

    fun registeredEntry(
        peer: PeerConfig,
        displayName: String?,
        recordedSeat: String?,
        seat: SeatdSeat?,
        transport: String,
    ): JsonObject {
        val seatName = seat?.seat ?: recordedSeat
        val display = displayName ?: seatName ?: peer.name
        val session = seat?.hostSession ?: peer.sessionId
        return buildJsonObject {
            put("name", peer.name)
            put("peerId", peer.name)
            put("displayName", display)
            seatName?.let { put("seat", it) }
            put("sessionId", session)
            put("transport", transport)
            put("label", formatLabel(display, seatName, peer.name, session, transport))
        }
    }

    fun seatEntry(seat: SeatdSeat, socket: String?): JsonObject {
        val peerId = seat.pid?.let { "cc-$it" } ?: seat.seat
        val session = seat.hostSession ?: seat.seat
        val transport = seatTransportOf(seat, socket != null)
        return buildJsonObject {
            put("name", seat.seat)
            put("peerId", peerId)
            put("displayName", seat.seat)
            put("seat", seat.seat)
            put("sessionId", session)
            put("transport", transport)
            put("source", "seatd")
            socket?.let { put("socket", it) }
            seat.activity?.let { put("activity", it) }
            put("label", formatLabel(seat.seat, seat.seat, peerId, session, transport))
        }
    }

    private fun formatLabel(
        display: String,
        seat: String?,
        peerId: String,
        session: String,
        transport: String,
    ): String {
        val details = buildList {
            seat?.let { add("seat: $it") }
            add("id: $peerId")
            add("session: $session")
            add("transport: $transport")
        }
        return "$display (${details.joinToString(" · ")})"
    }

    private fun tool(
        name: String,
        description: String,
        required: List<String> = emptyList(),
        optional: Map<String, String> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object")
            putJsonObject("properties") {
                required.forEach { prop -> putJsonObject(prop) { put("type", JSON_SCHEMA_STRING) } }
                optional.forEach { (prop, type) -> putJsonObject(prop) { put("type", type) } }
            }
            put("required", JsonArray(required.map(::JsonPrimitive)))
        }
    }
}
