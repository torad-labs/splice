// The WebSocket a codex peer speaks on a real Unix socket: what it takes for an upgrade, and which frames make a
// message. The app-server's side is raw bytes, so it can send what no WebSocket library would.
package splice.sessions.peerhost.codex

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.Writer
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64

class CodexSocketTest {
    @TempDir
    lateinit var dir: Path

    private val switching = "HTTP/1.1 101 Switching Protocols"
    private val upgrading = listOf("Upgrade: websocket", "Connection: Upgrade")
    private var servers = 0

    /** Runs [check] on a client of an app-server that answers the upgrade with [status], [headers] and the accept
     *  digest, then sends [frames]. */
    private fun <T> connected(
        status: String,
        headers: List<String>,
        frames: List<ByteArray>,
        check: (CodexSocket) -> T,
    ): T {
        val address = UnixDomainSocketAddress.of(dir.resolve("app-server-${servers++}.sock"))
        return ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { listener ->
            listener.bind(address)
            Thread { listener.accept().use { server -> answer(server, listOf(status) + headers, frames) } }
                .apply { isDaemon = true }.start()
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            channel.connect(address)
            CodexSocket(channel).use(check)
        }
    }

    private fun answer(server: SocketChannel, lines: List<String>, frames: List<ByteArray>) {
        val request = Channels.newInputStream(server).bufferedReader(Charsets.US_ASCII)
        val asked = generateSequence { request.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val key = asked.first { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(':').trim()
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray(Charsets.US_ASCII))
        val accept = "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(digest)}"
        val output = Channels.newOutputStream(server)
        output.write((lines + accept + "" + "").joinToString("\r\n").toByteArray(Charsets.US_ASCII))
        frames.forEach(output::write)
        // Holds the connection until the client hangs up, so no frame is lost to a close.
        request.transferTo(Writer.nullWriter())
    }

    private fun upgrades(status: String, headers: List<String>): Boolean =
        connected(status, headers, emptyList()) { it.handshake() }

    /** What the client receives once the server has sent [frames], each a first byte and its text. */
    private fun received(vararg frames: Pair<Int, String>): String? {
        val bytes = frames.map { (first, text) ->
            byteArrayOf(first.toByte(), text.length.toByte()) + text.toByteArray()
        }
        return connected(switching, upgrading, bytes) { socket ->
            assertTrue(socket.handshake())
            socket.receive()
        }
    }

    @Test
    fun `only status 101 opens the WebSocket`() {
        assertTrue(upgrades(switching, upgrading))
        assertFalse(upgrades("HTTP/1.1 1010 Switching Protocols", upgrading))
    }

    @Test
    fun `an answer that does not name the upgrade opens no WebSocket`() {
        assertTrue(upgrades(switching, listOf("upgrade: WebSocket", "connection: keep-alive, upgrade")))
        assertFalse(upgrades(switching, listOf("Connection: Upgrade")))
        assertFalse(upgrades(switching, listOf("Upgrade: websocket")))
        assertFalse(upgrades(switching, listOf("Upgrade: h2c", "Connection: Upgrade")))
    }

    @Test
    fun `an answer's headers may hold 16 KiB and not one byte more`() {
        // The status line, the two upgrade headers, the padding's own name and the 50 bytes of the accept header, each
        // with its line end, and the blank line.
        val named = listOf(switching, "Upgrade: websocket", "Connection: Upgrade", "X-Pad: ", "x".repeat(50), "")
        val room = 16_384 - named.sumOf { it.length + 2 }
        assertTrue(upgrades(switching, upgrading + "X-Pad: ${"x".repeat(room)}"))
        val failure = assertThrows(IOException::class.java) {
            upgrades(switching, upgrading + "X-Pad: ${"x".repeat(room + 1)}")
        }
        assertEquals("the Codex app-server did not upgrade", failure.message)
    }

    @Test
    fun `a message is a text frame and its continuations, with a ping between them answered`() {
        assertEquals("one two three", received(TEXT to "one ", PING to "p", MORE to "two ", LAST to "three"))
        assertEquals("{}", received(WHOLE_TEXT to "{}"))
    }

    @Test
    fun `frames that make no text message end the connection`() {
        val broken = mapOf(
            "a binary message" to listOf(WHOLE_BINARY to "{}"),
            "a continuation of nothing" to listOf(LAST to "{}"),
            "a second message inside the first" to listOf(TEXT to "{", WHOLE_TEXT to "}"),
        )
        broken.forEach { (what, frames) ->
            assertThrows(IOException::class.java, { received(*frames.toTypedArray()) }, what)
        }
    }
}

// The first byte of a frame: 0x80 marks a message's last frame, and the low bits hold the opcode.
private const val TEXT = 0x01
private const val MORE = 0x00
private const val LAST = 0x80
private const val WHOLE_TEXT = 0x81
private const val WHOLE_BINARY = 0x82
private const val PING = 0x89
