// What a peer's helper leaves when one step of its clean-up fails: the other steps still run, and the step that failed
// is done the next time. The helper is the real one, on its real socket. A folder with something in it stands where a
// file should be, since that is what neither an unlink nor an append can take.
package splice.sessions.peer.helper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.note.PeerNoteSocket
import splice.sessions.note.PeerTargets
import splice.sessions.peer.journal.PeerInbox
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

private const val PEER = "gary"

/** A lock whose release the filesystem fails, as a remote one can. The lock itself is [held], and real. */
private class LockThatFailsRelease(private val held: FileLock) :
    FileLock(held.channel(), held.position(), held.size(), held.isShared) {
    override fun isValid(): Boolean = held.isValid

    override fun release(): Unit = throw IOException("input/output error")
}

class PeerHelperCleanupTest {
    @TempDir
    lateinit var dir: Path

    private val user = System.getProperty("user.name").orEmpty()
    private val log = LogSink {}
    private val registryDir by lazy { Files.createDirectories(dir.resolve("sessions")) }
    private val registry by lazy { SessionRegistry(registryDir, RouteOfPid { SessionRoute.Unknown }) }

    private fun started(): RunningHelper {
        val request = PeerRequest(PEER, dir.toString(), listOf("*"))
        val answer = runBlocking { PeerStore(dir.resolve("settings")).register(request, emptySet()) }
        assertInstanceOf(PeerRegistration.Registered::class.java, answer)
        val runtime = Files.createDirectories(dir.resolve("run"))
        val sockets = PeerSockets(runtime, null, user)
        val places = listOf("settings", "state").map(dir::resolve)
        val setup = HelperSetup(PEER, places[0], places[1], listOf(registryDir), sockets, "test")
        val start = PeerHelper(setup, WallClock(System::currentTimeMillis)).start()
        return assertInstanceOf(HelperStart.Started::class.java, start).helper
    }

    /** Puts a folder that is not empty where [file] is, keeps the file, and puts it back once [blocked] is done. */
    private fun <T> inTheWay(file: Path, blocked: () -> T): T {
        val kept = Files.move(file, dir.resolve("kept"))
        val stuck = Files.createFile(Files.createDirectory(file).resolve("stuck"))
        try {
            return blocked()
        } finally {
            Files.delete(stuck)
            Files.delete(file)
            Files.move(kept, file)
        }
    }

    /** Serves [helper]'s inbox, writes [line] to its socket, and returns once the inbox has read it. */
    private fun tell(helper: RunningHelper, line: String) = runBlocking {
        val socket = PeerNoteSocket(Dispatchers.IO)
        val sender = PeerSender(helper.parts.socket.toString(), PEER)
        val inbox = PeerInbox(PeerJournal(helper.files.dir, log), socket, sender, log)
        val serving = launch(Dispatchers.IO) {
            helper.server(inbox, PeerTargets(registry), Dispatchers.IO, user).serve()
        }
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(helper.parts.socket))
            Channels.newOutputStream(channel).write("$line\n".toByteArray())
            channel.shutdownOutput()
            assertEquals(0, Channels.newInputStream(channel).readBytes().size, "the inbox read the line and hung up")
        }
        serving.cancelAndJoin()
    }

    @Test
    fun `a socket that cannot be removed leaves no helper json that says the helper runs`() {
        val helper = started()
        tell(helper, "not a frame")
        assertNotNull(HelperFiles().read(helper.files))

        inTheWay(helper.parts.socket) { helper.close() }

        assertFalse(Files.exists(helper.files.helperJson), "helper.json still names a helper that has stopped")
        assertTrue(registry.read().isEmpty(), "and no session lists it")
    }

    @Test
    fun `a registry record that could not be removed is removed the next time, and the inbox stays`() {
        val helper = started()
        val record = registryDir.resolve("${ProcessHandle.current().pid()}.json")
        assertEquals(listOf(PEER), registry.read().map { it.name })

        assertNotNull(inTheWay(record) { helper.parts.record.unlist() }, "the failure is said")
        assertNull(helper.parts.record.unlist())

        assertTrue(registry.read().isEmpty(), "a peer taken off the list is still listed")
        tell(helper, "still read")
        helper.close()
    }

    @Test
    fun `counts the log could not take are written once it can be, though nothing new was counted`() {
        val helper = started()
        tell(helper, "not a frame")

        inTheWay(helper.files.helperLog) { helper.heartbeat() }
        helper.heartbeat()

        val counts = Files.readAllLines(helper.files.helperLog).filter { "\"event\":\"counts\"" in it }
        assertEquals(1, counts.size, counts.toString())
        assertTrue("\"ignored line\":1" in counts.single(), counts.single())
        helper.close()
    }

    @Test
    fun `a peer whose lock could not be released starts again and takes messages`() {
        val files = PeerStateFiles(dir.resolve("state"), PEER)
        Files.createDirectories(files.dir)
        val channel = FileChannel.open(files.lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        HelperLock(channel, LockThatFailsRelease(channel.lock())).release()

        val helper = started()

        tell(helper, "not a frame")
        helper.close()
    }
}
