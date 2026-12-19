// NEW: Dec 16, 2026 — every Claude Code, Claude Desktop and agy session starts `splice peer mcp` for its splice-peers
// tools, and each one was a whole JVM: on Dec 16, 81 of them held 7.5 GiB together, 70 to 130 MB apiece, and the count
// grew with every session left open. The launcher now relays its session's stdio here, one line per POST, and this
// answers each line as that session's own bridge (PeerMcpStdio) would have answered it: the peer is picked from the
// relay process's kernel ancestry, never from anything the line or the form says, and a tool call goes on to the
// peer's own route with the peer's own key, as it did from the bridge's own process.
package splice.app.control.peer

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.app.cli.peer.LivePeerStdioProcesses
import splice.app.cli.peer.PeerMcpPost
import splice.app.cli.peer.PeerMcpStdio
import splice.app.cli.peer.PeerStdioPlace
import splice.app.cli.peer.StdioMgmtKey
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal const val PEER_MCP_RELAY_ENDPOINT = "/api/peers/mcp-relay"

// why: the relay is the launcher run as `splice peer mcp`; its process's last two words say so.
private val RELAY_WORDS = listOf("peer", "mcp")

/** One bridge per live relay process, kept while it lives, so a session's binding and its retry after a rotated key
 *  behave as they did in the bridge's own process. A relay sends one line at a time, so a bridge never runs twice
 *  at once. */
internal class PeerMcpRelay(
    private val settings: Path,
    private val mgmtKey: StdioMgmtKey,
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    private val bridges = ConcurrentHashMap<NativeProcess, PeerMcpStdio>()

    /** 200 with the JSON-RPC reply, 202 for a line that has none, 409 when the form names no live relay. */
    suspend fun answer(call: ApplicationCall) {
        val form = call.receiveParameters()
        val handle = form["pid"]?.toLongOrNull()?.let { ProcessHandle.of(it).orElse(null) }?.takeIf(::isRelay)
        val relay = handle?.let { caller -> processes.capture(caller.pid())?.let { caller to it } }
        val line = form["line"]
        if (relay == null || line == null) {
            PeerReplies.refuse(HttpStatusCode.Conflict, "no live `splice peer mcp` relay sent this").send(call)
            return
        }
        val (caller, identity) = relay
        if (!bridges.containsKey(identity)) bridges.keys.removeIf { !processes.live(it) }
        val bridge = bridges.computeIfAbsent(identity) {
            val place = PeerStdioPlace(
                env = EnvReader { null },
                settings = settings,
                controlBase = "http://127.0.0.1:${call.request.local.localPort}",
                mgmtKey = mgmtKey,
                cwd = Path.of(form["cwd"].orEmpty()),
                codexThread = form["thread"]?.takeIf(String::isNotEmpty),
            )
            PeerMcpStdio(
                env = EnvReader { null },
                processes = LivePeerStdioProcesses(PeerOwnerProcesses(caller = caller)),
                post = PeerMcpPost(ControlPlaneClient::post),
                place = place,
            )
        }
        val reply = withContext(io) { bridge.answer(line) }
        if (reply == null) {
            call.respondText("", ContentType.Application.Json, HttpStatusCode.Accepted)
        } else {
            call.respondText(reply, ContentType.Application.Json)
        }
    }

    private fun isRelay(handle: ProcessHandle): Boolean =
        handle.info().arguments().orElse(null)?.takeLast(RELAY_WORDS.size) == RELAY_WORDS
}
