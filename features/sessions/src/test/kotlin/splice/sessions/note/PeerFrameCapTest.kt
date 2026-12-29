// An inbox reads a message as one line of JSON and drops a line past 65,536 bytes. A text's quotes, backslashes and
// line ends each take two bytes there, so a text inside its own cap can still make a line nobody reads: its sender is
// told, and nothing is written.
package splice.sessions.note

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** The longest line a peer's inbox takes (docs/specs/peer-messaging.md 1.3), without the newline that ends it. */
private const val LINE_CAP = 65_536

class PeerFrameCapTest {
    @TempDir
    lateinit var dir: Path

    private val gary = PeerSender("/run/user/1000/cc-socks/42.sock", "gary")
    private val inbox by lazy { dir.resolve("cc/1.sock") }
    private val listening by lazy {
        val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createDirectory(dir.resolve("cc"), ownerOnly)
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(inbox))
            Files.setPosixFilePermissions(inbox, PosixFilePermissions.fromString("rw-------"))
        }
    }

    @AfterEach
    fun close() = listening.close()

    private suspend fun send(text: String): SendOutcome {
        val target = SessionRecord(
            sessionId = "s-1",
            name = null,
            status = SessionStatus("idle"),
            route = SessionRoute.Unknown,
            availability = SessionAvailability.LIVE,
            process = SessionProcess(1, null, null, 1, inbox.toString()),
            client = SessionClient(null, "2.1.305", peerProtocol = 1),
        )
        return PeerNoteSocket(Dispatchers.IO, newId = { "id-1" }).send(target, text, gary)
    }

    /** What [text]'s message leaves for more text, when each character of it is written as one byte. */
    private fun room(text: String): Int =
        LINE_CAP - PeerWire.encodeMessage("id-1", "s-1", text, gary).trimEnd('\n').toByteArray().size

    @Test
    fun `a text inside its cap whose line would pass the inbox's is refused with 413 and nothing is written`() {
        listening.configureBlocking(false)

        val outcome = runBlocking { send("\"".repeat(PEER_MAX_TEXT_BYTES)) }

        assertEquals(413, assertInstanceOf(SendOutcome.Refused::class.java, outcome).httpStatus)
        assertNull(listening.accept(), "an inbox would have dropped this line, and the sender was told it was sent")
    }

    @Test
    fun `a message whose line is exactly the longest an inbox takes goes whole, and one byte more is refused`() {
        listening
        val quotes = "\"".repeat(32_600)
        val longest = quotes + "x".repeat(room(quotes))
        val line = runBlocking {
            val received = async(Dispatchers.IO) {
                listening.accept().use { Channels.newInputStream(it).readBytes().toString(Charsets.UTF_8) }
            }
            assertEquals(SendOutcome.Submitted("id-1"), send(longest))
            received.await()
        }
        assertEquals(LINE_CAP, line.trimEnd('\n').toByteArray().size)

        assertInstanceOf(SendOutcome.Refused::class.java, runBlocking { send(longest + "x") })
    }
}
