package splice.sessions.peerhost

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.control.mcp.inprocess.InProcessMcpHost
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.core.mcp.McpHarness
import splice.core.mcp.PEER_MCP_SERVER
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.OwnedHarness
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peercontrol.PEER_MCP_ENDPOINT
import splice.sessions.peercontrol.PeerMcpWire

/** Owner ancestry and liveness source for [PeerMcpBridge]. */
internal interface PeerStdioProcesses {
    public fun ancestors(): List<NativeProcess>

    public fun live(owner: NativeProcess): Boolean

    public fun agyHarness(): OwnedHarness? = null

    /** The Claude Code this bridge serves, when that is the nearest harness above it. */
    public fun claudeHarness(): NativeProcess? = null
}

/** Control-plane POST transport for [PeerMcpBridge]. */
internal fun interface PeerMcpPost {
    public operator fun invoke(endpoint: String, bearer: String, body: String, timeoutMs: Int): PostReading
}

internal class LivePeerStdioProcesses(private val processes: PeerOwnerProcesses = PeerOwnerProcesses()) :
    PeerStdioProcesses {
    override fun ancestors(): List<NativeProcess> = processes.ancestors()

    override fun live(owner: NativeProcess): Boolean = processes.live(owner)

    override fun agyHarness(): OwnedHarness? =
        processes.harnessAncestor(enclosingOwners = agyBridgeOwner)
            ?.takeIf { it.program == McpHarness.AGY.wire || it.program == DESKTOP_PEER_BRIDGE }

    override fun claudeHarness(): NativeProcess? =
        processes.harnessAncestor()?.takeIf { it.program == McpHarness.CLAUDE.wire }?.process
}

/** A stdio session picks its peer from kernel ancestry, never from tool arguments or an inherited key. */
internal class PeerMcpBridge(
    private val processes: PeerStdioProcesses = LivePeerStdioProcesses(),
    private val post: PeerMcpPost = PeerMcpPost(ControlPlaneClient::post),
    place: PeerStdioPlace,
    work: FleetCurrentWork? = null,
) {
    private val local = LocalPeerTools(work)
    private val protocol = InProcessMcpHost { _, _, _ -> local }
    private val endpoint = "${place.controlBase}$PEER_MCP_ENDPOINT"
    private val owner = PeerStdioOwner(place, processes, post, "${place.controlBase}/api/peers")
    private var binding: OwnedPeer? = null

    public suspend fun answer(line: String): String? {
        val request = JsonScalars.objectOrNull(Json, line)
        val method = JsonScalars.str(request, "method")
        val params = request?.get("params") as? JsonObject
        if (method == "tools/list") local.discover()
        if (method != "tools/call" || JsonScalars.str(params, "name") == CURRENT_WORK_TOOL) {
            return protocol.post(PEER_MCP_SERVER, null, line, null, null)?.body
        }
        return forward(line, request?.get("id"))
    }

    private fun forward(line: String, id: JsonElement?): String? {
        val hadCached = binding != null
        val resolved = binding?.let { ResolvedPeer(it) } ?: owner.resolve()
        binding = resolved.owned
        val firstKey = liveKey(binding)
        if (firstKey == null) {
            binding = null
            val failure = resolved.failure
            return if (hadCached) {
                retryResolved(line, id, rejectedKey = null, fallback = failure)
            } else {
                unavailable(id, failure)
            }
        }
        val firstResult = post(endpoint, firstKey, line, CALL_TIMEOUT_MS)
        val okBody = okBody(firstResult)
        if (okBody != null) return okBody
        // Only a refused key or owner is asked again: the daemon checks both before it runs a call, and after any other
        // failure the call may have run.
        val refused = refusedOwner(firstResult)
        if (refused) binding = null
        return if (refused && hadCached) {
            retryResolved(line, id, rejectedKey = firstKey, fallback = firstResult)
        } else {
            unavailable(id, firstResult)
        }
    }

    private fun retryResolved(
        line: String,
        id: JsonElement?,
        rejectedKey: String?,
        fallback: PostReading?,
    ): String? {
        val resolved = owner.resolve()
        binding = resolved.owned
        val freshKey = liveKey(binding)
        if (freshKey == null || freshKey == rejectedKey) {
            binding = null
            return unavailable(id, resolved.failure ?: fallback)
        }
        val retryResult = post(endpoint, freshKey, line, CALL_TIMEOUT_MS)
        val okBody = okBody(retryResult)
        if (okBody != null) return okBody
        if (refusedOwner(retryResult)) binding = null
        return unavailable(id, retryResult)
    }

    private fun liveKey(owned: OwnedPeer?): String? =
        owned?.takeIf { processes.live(it.owner) }?.key()

    private fun okBody(result: PostReading): String? =
        (result as? PostReading.Answered)?.reply?.takeIf { it.status in ControlPlaneClient.OK_RANGE }?.body

    /** Whether the daemon answered that the key or the peer's owner does not hold, before running anything. */
    private fun refusedOwner(result: PostReading?): Boolean =
        result is PostReading.Answered &&
            (result.reply.status == HttpStatus.UNAUTHORIZED || result.reply.status == HttpStatus.FORBIDDEN)

    private fun unavailable(id: JsonElement?, result: PostReading?): String? {
        val status = (result as? PostReading.Answered)?.reply?.status
        val reason = when {
            result == PostReading.CutAfterSending ->
                "the control plane stopped answering; the message may have gone out"
            result == PostReading.NotConnected -> "the control plane is not reachable"
            status == null || status in ControlPlaneClient.OK_RANGE || refusedOwner(result) ->
                "no live auto-subscribed harness owns this MCP session"
            else -> "the control plane answered HTTP $status; a call it had started may have taken effect"
        }
        return id?.let {
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", local.unavailable(reason))
            }.toString()
        }
    }
}

/** Discovery needs no peer credential and can finish before a harness's SessionStart hook runs. */
private class LocalPeerTools(private val work: FleetCurrentWork?) : InProcessMcpServer {
    private var advertised = false

    suspend fun discover() {
        advertised = work?.discover() == true
    }

    override fun tools(): JsonArray =
        if (advertised && work != null) JsonArray(PeerMcpWire.tools + work.schema) else PeerMcpWire.tools

    override suspend fun call(tool: String, arguments: JsonObject, session: String?): JsonObject {
        val view = work?.read(arguments) ?: return unavailable("no current assignment or invalid arguments")
        return buildJsonObject {
            put("isError", false)
            putJsonArray("content") {
                add(buildJsonObject { put("type", "text"); put("text", view.toString()) })
            }
        }
    }

    override fun resources(): JsonArray = JsonArray(emptyList())

    override fun read(uri: String): JsonArray? = null

    fun unavailable(reason: String): JsonObject = buildJsonObject {
        put("isError", true)
        putJsonArray("content") {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", buildJsonObject { put("status", "unavailable"); put("reason", reason) }.toString())
                },
            )
        }
    }
}
