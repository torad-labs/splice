package splice.sessions.peercontrol

import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.core.install.HostSystem
import splice.core.mcp.McpHarness
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.ProcessEnvironment
import splice.storage.process.LinuxProc
import splice.upstream.codemode.ProcessDispatchers
import java.nio.ByteOrder
import java.nio.file.Files

public const val PEER_MCP_SESSION_ENDPOINT: String = "$PEER_MCP_ENDPOINT/session"

private const val PEER_LOOPBACK = "127.0.0.1"
private val indirectHeaders = setOf("origin", "forwarded", "via", "x-real-ip", "authorization")

/** The launcher execs Claude Code in place. Only that registered process, not an arbitrary child, can speak
 *  directly. Re-prove the socket and active key generation on every request, including after a daemon handover. */
public class PeerMcpSession(
    private val store: PeerStore,
    private val tools: PeerMcpTools,
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    private val sockets = PeerClientSockets()
    private val processes = PeerOwnerProcesses()
    private val environment by lazy { ProcessEnvironment() }

    /** Keep stdio when the kernel cannot show the caller, or when a seat needs its own local JVM tools. */
    public suspend fun supported(pid: Long): Boolean = withContext(io) {
        sockets.readable(pid) &&
            environment.holds(pid, "SPLICE_PEER_MCP") { it == "jvm" } == false &&
            environment.holds(pid, "SPLICE_CURRENT_WORK") { it == "1" } == false
    }

    public suspend fun guarded(call: ApplicationCall) {
        val connection = call.request.local
        val loopback = connection.remoteAddress == PEER_LOOPBACK && connection.localAddress == PEER_LOOPBACK
        val indirect = call.request.headers.names().any {
            it.lowercase() in indirectHeaders || it.startsWith("X-Forwarded-", ignoreCase = true)
        }
        if (!loopback || indirect) {
            PeerReplies.refuse(HttpStatusCode.Forbidden, "direct local sessions only").send(call)
            return
        }
        val principal = withContext(io) {
            Cancellables.runCatchingCancellable { principal(connection.remotePort, connection.localPort) }
                .getOrElse { failure ->
                    HandledFailures.record("peer_session.connection", failure)
                    null
                }
        }
        when {
            principal == null -> PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized").send(call)
            call.request.httpMethod == HttpMethod.Post -> tools.answer(call, principal, Headers.Empty)
            else -> {
                call.response.header(HttpHeaders.Allow, HttpMethod.Post.value)
                PeerReplies.refuse(HttpStatusCode.MethodNotAllowed, "this endpoint answers each POST inline").send(call)
            }
        }
    }

    /** No auto-attachment here. In particular an MCP client cannot register itself or borrow an enclosing peer. */
    private fun principal(clientPort: Int, serverPort: Int): PeerPrincipal? {
        val snap = store.snapshot
        val inode = sockets.inode(clientPort, serverPort) ?: return null
        val (name, owner) = snap.nativeOwners.entries.singleOrNull { (peer, process) ->
            val nativeClaude = peer in snap.nativeInboxes && snap.harnesses[peer] == McpHarness.CLAUDE.definition.wire
            nativeClaude && peer == "cc-${process.pid}" && sockets.holds(process.pid, inode)
        } ?: return null
        if (!processes.live(owner)) return null
        val active = snap.byKeyHash.getValue(snap.peers.getValue(name).keySha256)
        val key = store.ownedKeys.read(name, active.sessionId, owner, active.generation) ?: return null
        return store.principal("Bearer $key")?.takeIf { it == active }
    }
}

// Linux tcp{,6} rows: slot, local endpoint, remote endpoint, state, queues, timer, retries, uid, timeout, inode.
private const val CLIENT_TCP_STATE = 3
private const val CLIENT_TCP_UID = 7
private const val CLIENT_TCP_INODE = 9
private const val CLIENT_PORT_RADIX = 16
private const val CLIENT_PORT_WIDTH = 4

/** The client end of a connection to 127.0.0.1, including a dual-stack client's IPv4-mapped socket. Linux prints
 *  each address as native-endian 32-bit words. Inspect descriptors of registered candidates only, not all of /proc. */
private class PeerClientSockets {
    private val proc = LinuxProc()
    private val linux = HostSystem().os == HostSystem.Os.LINUX
    private val spaces = Regex("\\s+")
    private val little = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
    private val v4 = if (little) "0100007F" else "7F000001"
    private val mapped = (if (little) "0000000000000000FFFF0000" else "00000000000000000000FFFF") + v4

    fun readable(pid: Long): Boolean {
        val ipv6 = proc.network("tcp6")
        val tables = Files.isReadable(proc.network("tcp")) && (Files.notExists(ipv6) || Files.isReadable(ipv6))
        return linux && tables && Files.isReadable(proc.process(pid).resolve("fd"))
    }

    fun inode(clientPort: Int, serverPort: Int): String? {
        if (!linux || !Files.isReadable(proc.network("tcp"))) return null
        val uid = proc.uid() ?: return null
        return socket("tcp", v4, clientPort, serverPort, uid)
            ?: if (Files.isReadable(proc.network("tcp6"))) socket("tcp6", mapped, clientPort, serverPort, uid) else null
    }

    private fun socket(table: String, address: String, clientPort: Int, serverPort: Int, uid: Long): String? {
        val local = endpoint(address, clientPort)
        val remote = endpoint(address, serverPort)
        return Files.newBufferedReader(proc.network(table)).useLines { rows ->
            rows.filter { it.contains(local) }.mapNotNull { row ->
                val fields = row.trim().split(spaces, limit = CLIENT_TCP_INODE + 2)
                fields.getOrNull(CLIENT_TCP_INODE)
                    ?.takeIf { fields[1] == local && fields[2] == remote && fields[CLIENT_TCP_STATE] == "01" }
                    ?.takeIf { fields[CLIENT_TCP_UID] == uid.toString() && (it.toLongOrNull() ?: 0L) > 0L }
            }.singleOrNull()
        }
    }

    private fun endpoint(address: String, port: Int): String =
        address + ":" + port.toString(CLIENT_PORT_RADIX).uppercase().padStart(CLIENT_PORT_WIDTH, '0')

    fun holds(pid: Long, inode: String): Boolean = Cancellables.runCatchingCancellable {
        inode in proc.socketInodes(pid) && Files.getOwner(proc.process(pid)) == Files.getOwner(proc.self)
    }.getOrElse { failure ->
        // A different session may have exited since the snapshot was taken.
        HandledFailures.record("peer_session.descriptors", failure)
        false
    }
}
