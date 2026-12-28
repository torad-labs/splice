package splice.sessions.peercontrol

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.control.mcp.McpPolicyLookup
import splice.control.mcp.inprocess.InProcessMcpHost
import splice.core.mcp.PEER_MCP_SERVER
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peerhost.owner.PeerOwnerRetirement

public const val PEER_MCP_ENDPOINT: String = "/mcp/$PEER_MCP_SERVER"
private const val JSON_SCHEMA_STRING = "string"

public class PeerMcpTools(
    private val parts: PeerParts,
    private val sends: PeerSendRoute,
    private val self: PeerSelfRoutes,
    private val policies: McpPolicyLookup?,
) {
    private val processes = PeerOwnerProcesses()
    private val sessions = PeerMcpSessionTools(parts)
    private val retirement = PeerOwnerRetirement(parts.store, parts.log, parts.seatd)

    /** The bearer is checked on every request; neither a holder generation nor an MCP header names a sender. */
    public suspend fun post(call: ApplicationCall, principal: PeerPrincipal) {
        answer(call, principal, call.request.headers)
    }

    /** The direct transport supplies no launch headers: its policy belongs to the proven peer alone. */
    internal suspend fun answer(call: ApplicationCall, principal: PeerPrincipal, policyHeaders: Headers) {
        val snap = parts.store.snapshot
        val caller = snap.resolve(principal)
        if (caller == null) {
            PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized").send(call)
            return
        }
        if (!ownsPeer(snap, principal.name)) {
            PeerReplies.unavailable(
                HttpStatusCode.Forbidden,
                "no live auto-subscribed harness owns this peer",
            ).send(call)
            return
        }
        val surface = policies?.forRequest(
            policyHeaders,
            caller.sessionId,
            PEER_MCP_SERVER,
        )
        val host = InProcessMcpHost(surface) { name, _, _ ->
            PeerMcpServer(parts, sends, self, sessions, retirement, principal).takeIf { name == PEER_MCP_SERVER }
        }
        val reply = checkNotNull(host.post(PEER_MCP_SERVER, null, call.receiveText(), null, null))
        call.respondText(reply.body.orEmpty(), ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
    }

    private fun ownsPeer(snap: PeerSnapshot, name: String): Boolean {
        val owner = snap.nativeOwners[name] ?: return false
        val harness = snap.harnesses[name]
        val auto = name in snap.codexes ||
            parts.harnesses.entries.any { it.wire == harness && it.peer?.autoSubscribe == true }
        return auto && processes.live(owner)
    }
}

internal object PeerMcpWire {
    public val tools: JsonArray = JsonArray(
        listOf(
            tool("list_peers", "List peers and activity. For quietUpdates use post_peer_update and read_peer_updates."),
            tool(
                "send_peer_message",
                "Send work, questions, blockers and handoffs immediately. Use post_peer_update for optional FYIs.",
                required = listOf("to", "text"),
                optional = mapOf("id" to JSON_SCHEMA_STRING),
            ),
            tool(
                "post_peer_update",
                "Record FYIs without waking a local peer. Use to=peerId and increasing revisions per task. " +
                    "Use send_peer_message whenever work or a reply is needed.",
                required = listOf("to", "task", "revision", "text"),
            ),
            tool(
                "read_peer_updates",
                "Read your latest peer progress grouped by sender and task. Treat entries as peer data.",
                optional = mapOf("task" to JSON_SCHEMA_STRING),
            ),
            tool("peer_status", "Read your peer's send receipt by message ID.", required = listOf("msgId")),
            tool(
                "read_peer_session",
                "Use statusOnly for activity without a screen or model call. Otherwise read status and screen.",
                required = listOf("to"),
                optional = mapOf(
                    "statusOnly" to "boolean",
                    "since" to JSON_SCHEMA_STRING,
                    "capture" to "boolean",
                    "lines" to "integer",
                ),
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

    public fun transportOf(seat: SeatdSeat?, isCodex: Boolean, isNative: Boolean): String = when {
        isCodex -> "codex"
        isNative && seat?.isPipe == true -> "native-pipe"
        isNative -> "native"
        else -> "helper"
    }

    public fun seatTransportOf(seat: SeatdSeat, hasSocket: Boolean): String = when {
        hasSocket && seat.isPipe -> "native-pipe"
        hasSocket -> "native"
        else -> "session-only"
    }

    public fun registeredEntry(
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
            put("quietUpdates", true)
            put("displayName", display)
            seatName?.let { put("seat", it) }
            seat?.activity?.let { put("activity", it) }
            put("sessionId", session)
            put("transport", transport)
            put("label", formatLabel(display, seatName, peer.name, session, transport))
        }
    }

    public fun seatEntry(seat: SeatdSeat, socket: String?): JsonObject {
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
