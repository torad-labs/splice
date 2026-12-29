// The program Claude Desktop runs for each MCP server, as a process between a caller's lines and a daemon's socket.
package splice.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One message as it reached the daemon, its header names in lower case. */
private data class Relayed(val headers: Map<String, String>, val body: String)

/** A daemon's socket that sends [answer]'s bytes as they are, and says to a GET that it answers the server itself. */
private class RelayDaemon(private val answer: (Relayed) -> String) : AutoCloseable {
    private val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    val port: Int get() = socket.localPort

    init {
        pool.execute(::accept)
    }

    private fun accept() {
        while (true) {
            val peer = try {
                socket.accept()
            } catch (failure: SocketException) {
                if (socket.isClosed) return
                throw failure
            }
            pool.execute { peer.use(::serve) }
        }
    }

    private fun serve(peer: Socket) {
        val input = peer.getInputStream()
        var head = ""
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            check(byte >= 0) { "the relay left inside a request's headers" }
            head += byte.toChar()
        }
        val headers = head.lines().drop(1).filter { ':' in it }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0).decodeToString()
        val said = if (head.startsWith("GET ")) {
            "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n"
        } else {
            answer(Relayed(headers, body))
        }
        peer.getOutputStream().write(said.toByteArray())
    }

    override fun close() {
        socket.close()
        pool.shutdownNow()
    }
}

class DesktopMcpRelayTest {
    @TempDir
    lateinit var dir: Path

    // Longer than the relay reads whole before it knows what a line is.
    private val padding = " ".repeat(70_000)
    private val result = """{"jsonrpc":"2.0","id":7,"result":{"ready":true}}"""

    @BeforeEach
    fun needsPerl() {
        val perl = ProcessBuilder("/usr/bin/env", "perl", "-MJSON::PP", "-MTime::HiRes", "-e", "1").start()
        assumeTrue(perl.waitFor() == 0, "this machine has no Perl")
    }

    /** What Desktop reads after it wrote [lines] and closed its side. */
    private fun relayed(daemon: RelayDaemon, vararg lines: String): List<String> {
        val script = dir.resolve("relay.pl")
        Files.writeString(script, checkNotNull(javaClass.getResource("/desktop-mcp-relay.pl")).readText())
        val key = dir.resolve("key")
        Files.writeString(key, "fixture\n")
        val words = listOf("/usr/bin/env", "perl", "$script", "${daemon.port}", "$key", "visual", "/bin/false")
        val process = ProcessBuilder(words).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { it.write(lines.joinToString("") { line -> line + "\n" }.toByteArray()) }
        val answers = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.waitFor())
        return answers
    }

    private fun json(body: String, vararg headers: String): String =
        (listOf("HTTP/1.1 200 OK", "Content-Length: ${body.length}") + headers).joinToString("\r\n") + "\r\n\r\n$body"

    private fun chunk(text: String, extension: String = ""): String =
        "${text.length.toString(16)}$extension\r\n$text\r\n"

    private fun chunked(body: String): List<String> =
        RelayDaemon { "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n$body" }.use { daemon ->
            relayed(daemon, """{"jsonrpc":"2.0","id":7,"method":"tools/list"}""")
        }

    @Test
    fun `an answer cut off between or inside its chunks is an error, never a part of the answer`() {
        val broken = mapOf(
            "a chunk shorter than its size" to "5\r\n{",
            "no last chunk" to chunk(result),
            "a size that is no number" to chunk(result) + "zz\r\n\r\n",
            "no line end after a chunk" to chunk(result).removeSuffix("\r\n") + "0\r\n\r\n",
            "nothing after the last size" to chunk(result) + "0\r\n",
        )
        for ((what, body) in broken) {
            val said = chunked(body).single()
            assertTrue("\"error\"" in said && "\"id\":7" in said && "without a whole answer" in said, "$what: $said")
        }
        val (start, rest) = result.take(9) to result.drop(9)
        val whole = chunk(start, extension = ";part=1") + chunk(rest) + "0\r\nX-Sum: 1\r\n\r\n"
        assertEquals(listOf(result), chunked(whole))
    }

    @Test
    fun `a long initialize still gives the session and version to the message after it`() {
        val listed = ConcurrentHashMap<String, String>()
        val opened = """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18"}}"""
        val daemon = RelayDaemon { asked ->
            if ("initialize" in asked.body) {
                json(opened, "Mcp-Session-Id: session-1")
            } else {
                listed.putAll(asked.headers)
                json(result)
            }
        }
        val answers = daemon.use {
            relayed(
                it,
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}$padding}""",
                """{"jsonrpc":"2.0","id":7,"method":"tools/list"}""",
            )
        }
        assertEquals(listOf(opened, result), answers)
        assertEquals("session-1", listed["mcp-session-id"])
        assertEquals("2025-06-18", listed["mcp-protocol-version"])
    }

    @Test
    fun `a long notification is taken before the message after it is sent`() {
        val next = CountDownLatch(1)
        val overtaken = AtomicBoolean()
        val daemon = RelayDaemon { asked ->
            if ("notifications/" in asked.body) {
                overtaken.set(next.await(500, TimeUnit.MILLISECONDS))
                "HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n"
            } else {
                next.countDown()
                json(result)
            }
        }
        val answers = daemon.use {
            relayed(
                it,
                """{"jsonrpc":"2.0","method":"notifications/progress","params":{}$padding}""",
                """{"jsonrpc":"2.0","id":7,"method":"tools/list"}""",
            )
        }
        assertEquals(listOf(result), answers)
        assertFalse(overtaken.get(), "the call reached the daemon while it still held the notification")
    }

    @Test
    fun `long calls go side by side`() {
        val both = CyclicBarrier(2)
        val daemon = RelayDaemon {
            both.await(10, TimeUnit.SECONDS)
            json(result)
        }
        val call = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"feed"}$padding}"""
        assertEquals(listOf(result, result), daemon.use { relayed(it, call, call) })
    }
}
