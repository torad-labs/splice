// NEW: Dec 29, 2026: what a session's peer tools do when the daemon answers with a failure, over a real HTTP control
// plane: a call the daemon may have run is never sent again, and the session is told the status it got.
package splice.sessions.peerhost

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PEER_MCP_ENDPOINT
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val PEER = "worker"
private const val LIST = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_peers"}}"""
private const val SEND =
    """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"send_peer_message","arguments":{"to":"lead"}}}"""
private const val DONE = """{"jsonrpc":"2.0","id":1,"result":{"isError":false}}"""
private const val NO_OWNER = "no live auto-subscribed harness owns this MCP session"

class PeerMcpFailureTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { PeerStore(dir) }
    private val daemon = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    /** The tool calls the daemon ran, in order. */
    private val ran = CopyOnWriteArrayList<String>()

    @AfterEach
    fun stop() = daemon.stop(0)

    /** A session bound to [PEER] and a daemon that answers its calls with [answer]. */
    private fun session(answer: (String) -> Int): PeerMcpBridge {
        val owner = NativeProcess(pid = 4101L, procStart = "100", pidDomain = "host")
        runBlocking {
            store.register(PeerRequest(PEER, dir.toString(), listOf("*"), owner, harness = "agy"), emptySet())
        }
        daemon.createContext(PEER_MCP_ENDPOINT) { exchange ->
            val line = exchange.requestBody.readBytes().decodeToString()
            val status = answer(line)
            val body = (if (status == HttpURLConnection.HTTP_OK) DONE else """{"error":"failed"}""").toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        daemon.start()
        val processes = object : PeerStdioProcesses {
            override fun ancestors(): List<NativeProcess> = listOf(owner)
            override fun live(owner: NativeProcess): Boolean = true
        }
        val place = PeerStdioPlace(dir, "http://127.0.0.1:${daemon.address.port}", { null }, dir, codexThread = null)
        return PeerMcpBridge(processes, place = place)
    }

    @Test
    fun `a message the daemon sent before it failed is not sent again under a new key`(): Unit = runBlocking {
        val session = session { line ->
            ran += line
            if (line == SEND) {
                runBlocking { store.rotate(PEER) }
                HttpURLConnection.HTTP_INTERNAL_ERROR
            } else {
                HttpURLConnection.HTTP_OK
            }
        }
        assertEquals(DONE, session.answer(LIST))

        val reply = checkNotNull(session.answer(SEND))

        assertEquals(listOf(LIST, SEND), ran.toList(), "the message went out twice")
        assertTrue("HTTP 500" in reply, reply)
        assertEquals(DONE, session.answer(LIST), "the next call reads the new key")
    }

    @Test
    fun `a call refused for its old key runs once under the new one`(): Unit = runBlocking {
        var replaced = false
        val session = session { line ->
            if (replaced) {
                replaced = false
                runBlocking { store.rotate(PEER) }
                HttpURLConnection.HTTP_UNAUTHORIZED
            } else {
                ran += line
                HttpURLConnection.HTTP_OK
            }
        }
        assertEquals(DONE, session.answer(LIST))
        replaced = true

        assertEquals(DONE, session.answer(SEND))

        assertEquals(listOf(LIST, SEND), ran.toList())
    }

    @Test
    fun `an outage under a live owner is reported as the daemon's status`(): Unit = runBlocking {
        val session = session { HttpURLConnection.HTTP_UNAVAILABLE }

        val reply = checkNotNull(session.answer(LIST))

        assertTrue("HTTP 503" in reply, reply)
        assertFalse(NO_OWNER in reply, reply)
    }

    @Test
    fun `a daemon that refuses the owner is still reported as no owner`(): Unit = runBlocking {
        val session = session { HttpURLConnection.HTTP_FORBIDDEN }

        val reply = checkNotNull(session.answer(LIST))

        assertTrue(NO_OWNER in reply, reply)
    }
}
