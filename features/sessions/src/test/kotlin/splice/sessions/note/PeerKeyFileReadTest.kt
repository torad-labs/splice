// The key file beside a session's registration, which holds the token its inbox checks: only a small regular file is
// one, and it is judged and read as one file, so what a link put in its place names is never read.
package splice.sessions.note

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

// The sends made while the key file is swapped back and forth. A look and a read that are two steps met a swap between
// them well within this many.
private const val SENDS = 3_000

/** The largest file taken for a key file. */
private const val KEY_FILE_CAP = 4_096

class PeerKeyFileReadTest {
    @TempDir
    lateinit var dir: Path

    private val registry by lazy { Files.createDirectory(dir.resolve("sessions")) }
    private val inbox by lazy { dir.resolve("cc/1.sock") }
    private val keyFile by lazy {
        val digest = MessageDigest.getInstance("SHA-256").digest(inbox.toString().toByteArray())
        registry.resolve("1.${HexFormat.of().formatHex(digest)}.key")
    }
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

    private fun key(token: String) = "{\"peerToken\":\"$token\"}"

    /** The first line the inbox reads when it is sent a message: the token it is shown, or the message itself. */
    private suspend fun opening(): String {
        listening
        val target = SessionRecord(
            sessionId = "s-1",
            name = null,
            status = SessionStatus("idle"),
            route = SessionRoute.Unknown,
            availability = SessionAvailability.LIVE,
            process = SessionProcess(1, null, null, 1, inbox.toString(), registryDir = registry.toString()),
            client = SessionClient(null, "2.1.305", peerProtocol = 1),
        )
        val sender = PeerSender("/run/user/1000/cc-socks/42.sock", "gary")
        val sent = PeerNoteSocket(Dispatchers.IO, newId = { "id-1" }).send(target, "hi", sender)
        assertEquals(SendOutcome.Submitted("id-1"), sent)
        val received = listening.accept().use { Channels.newInputStream(it).readBytes().toString(Charsets.UTF_8) }
        return received.lines().first()
    }

    @Test
    fun `a key file swapped for a link while messages go never lends them the token of the file the link names`() {
        val own = Files.writeString(dir.resolve("own.key"), key("its-own-token"))
        val other = Files.writeString(dir.resolve("other.key"), key("another-files-token"))
        Files.createLink(keyFile, own)
        val swap = registry.resolve("swap")
        val shown = runBlocking {
            val swapping = launch(Dispatchers.IO) {
                while (isActive) {
                    Files.move(Files.createSymbolicLink(swap, other), keyFile, StandardCopyOption.ATOMIC_MOVE)
                    Files.move(Files.createLink(swap, own), keyFile, StandardCopyOption.ATOMIC_MOVE)
                }
            }
            val lines = (1..SENDS).map { opening() }
            swapping.cancelAndJoin()
            lines.filter { "\"type\":\"auth\"" in it }.toSet()
        }

        assertEquals(setOf(PeerWire.encodeAuth("its-own-token").trimEnd()), shown)
    }

    @Test
    fun `a key file of the largest size is read, and one byte more is no key file`() = runBlocking {
        val auth = PeerWire.encodeAuth("its-own-token").trimEnd()
        Files.writeString(keyFile, key("its-own-token").padEnd(KEY_FILE_CAP))
        assertEquals(auth, opening())

        Files.writeString(keyFile, key("its-own-token").padEnd(KEY_FILE_CAP + 1))
        assertEquals(PeerWire.encodeMessage("id-1", "s-1", "hi", sender()).trimEnd(), opening())
    }

    private fun sender() = PeerSender("/run/user/1000/cc-socks/42.sock", "gary")
}
