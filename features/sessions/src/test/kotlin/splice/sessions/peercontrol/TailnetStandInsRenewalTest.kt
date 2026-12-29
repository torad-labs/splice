// A stand-in for a session on another of the owner's machines is only worth listing while it answers. One whose anchor
// was killed, or whose accept loop ended (a daemon briefly out of file descriptors), is made anew on the next step, so
// what a session here writes to the listed socket is read again.
//
// While a session here holds a message from one elsewhere, the receipt that ends it goes to the socket the message
// named. So the stand-in keeps that socket when the session is listed under another name, and when its machine stops
// listing it; with nothing held it goes. The lines about lost messages differ for messages that begin
// alike, and one machine's full rate keeps no other machine's line waiting.
//
// The other machines are faked; the registry folder, the sockets and the anchors are real, under a temporary folder.
package splice.sessions.peercontrol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.share.client.PeerDestination
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.upstream.LifecycleScope
import splice.upstream.Waiter
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

private const val THERE = "build-box"

// The longest a forwarded message, a killed anchor's end or a connection's close is waited for.
private const val WAIT_MS = 10_000L

/** The other machines: the sessions they list, the machine over its rate if one is, and what each was posted. */
private class SessionsThere : TailnetPeerSends {
    @Volatile
    var listed = listOf(RemotePeer("walk-b", THERE, transport = "native"))

    @Volatile
    var full: String? = null
    private val posted = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)

    /** The next message one of them was posted, and which. */
    fun next(): Pair<String, JsonObject> = runBlocking { withTimeout(WAIT_MS) { posted.receive() } }

    override suspend fun destination(to: String): PeerDestination = PeerDestination.Here(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted.send(machine to body)
        return if (machine == full) {
            TailnetPeerReply.Answered(429, buildJsonObject { put("error", "over the send rate") })
        } else {
            TailnetPeerReply.Answered(202, buildJsonObject { put("status", "accepted") })
        }
    }

    override suspend fun directory(): List<RemotePeer> = listed

    override suspend fun remote(query: String): List<RemotePeer> = directory().filter { it.answers(query) }

    override fun heard(peer: RemotePeer) = Unit
}

class TailnetStandInsRenewalTest {
    @TempDir
    lateinit var dir: Path

    private val user = System.getProperty("user.name").orEmpty()
    private val scope = LifecycleScope(Dispatchers.IO)
    private val served get() = checkNotNull(scope.coroutineContext[Job])
    private val sessions by lazy { Files.createDirectories(dir.resolve("sessions")) }
    private val there = SessionsThere()
    private val places by lazy {
        StandInPlaces(
            listOf(sessions),
            PeerSockets(Files.createDirectories(dir.resolve("run")), null, user),
            dir.toString(),
            HelperLog(dir.resolve("stand-ins.log"), WallClock { 0L }),
            user,
            scope,
        )
    }
    private val standIns by lazy {
        val services = PeerServices(shareEnabled = true, standIns = places)
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        val store = PeerStore(dir.resolve("settings"))
        val parts = PeerParts(store, registry, null, PeerServiceSource { services }, LogSink { })
        // a line that waits for a machine's rate waits for as long as the test runs
        TailnetStandIns(parts, there, TailnetPeerRows(parts, there), waiter = Waiter { awaitCancellation() })
    }

    @AfterEach
    fun stop() = runBlocking {
        served.cancelAndJoin()
        anchors().forEach { it.destroy() }
    }

    @Test
    fun `a stand-in whose anchor was killed is replaced by one that runs`() {
        val first = step()
        ProcessHandle.of(pid(first)).orElseThrow().destroyForcibly()

        // the daemon hears of the exit a moment after the signal, so the steps go on until one of them sees it
        val second = runBlocking {
            withTimeout(WAIT_MS) {
                while (pid(records().single()) == pid(first)) {
                    standIns.sync(places)
                    yield()
                }
                records().single()
            }
        }

        assertNotEquals(pid(first), pid(second), "the record names a process that runs")
        assertFalse(Files.exists(socket(first)), "and the dead one's socket is gone")
    }

    @Test
    fun `a stand-in whose accept loop ended is replaced, and a message to the new one goes on`() {
        val first = step()
        runBlocking { served.children.toList().forEach { it.cancelAndJoin() } }

        val second = step()

        assertNotEquals(socket(first), socket(second))
        val message = buildJsonObject {
            put("msgV", 1)
            put("msg_id", "m-7")
            put("type", "user")
            put("priority", "next")
            put("from", "uds:${dir.resolve("here.sock")}")
            putJsonObject("message") {
                put("role", "user")
                val envelope = "<cross-session-message from=\"uds:${dir.resolve("here.sock")}\" from-name=\"walk-a\">"
                put("content", "$envelope\nis the build green?\n</cross-session-message>")
            }
        }
        write(socket(second), message)
        assertEquals("is the build green?", JsonScalars.str(there.next().second, "text"))
    }

    @Test
    fun `a stand-in keeps its socket under another name, so its writer still hears of a message lost after that`() {
        val peer = there.listed.single()
        val first = step()
        carried(peer, "tell-1")
        write(socket(first), receipt("tell-1", "held"))
        // another machine's session takes the same name, so both are listed by their addresses
        there.listed += RemotePeer("walk-b", "laptop", transport = "native")
        runBlocking { standIns.sync(places) }

        val renamed = records().single { JsonScalars.str(it, "name") == "walk-b@$THERE" }
        assertEquals(socket(first), socket(renamed))
        write(socket(first), receipt("tell-1", "dropped"))
        val (machine, body) = there.next()
        assertEquals(THERE, machine)
        assertTrue("was not delivered (dropped)" in JsonScalars.str(body, "text").orEmpty(), "$body")
    }

    @Test
    fun `a stand-in no longer listed stays while a message is held, and its writer hears of the loss`() {
        val peer = there.listed.single()
        val first = step()
        carried(peer, "tell-1")
        write(socket(first), receipt("tell-1", "held"))
        there.listed = emptyList()
        runBlocking { standIns.sync(places) }
        assertTrue(records().isEmpty(), "no session lists it")

        there.listed = listOf(peer)
        assertEquals(socket(first), socket(step()), "listed again, at the same socket")

        there.listed = emptyList()
        runBlocking { standIns.sync(places) }
        write(socket(first), receipt("tell-1", "dropped"))
        assertEquals("walk-b", JsonScalars.str(there.next().second, "to"))
        runBlocking { standIns.sync(places) }
        assertFalse(Files.exists(socket(first)), "nothing is held any more, so it is gone")
    }

    @Test
    fun `a stand-in no longer listed goes when the message it carried is not held`() {
        val first = step()
        carried(there.listed.single(), "tell-1")
        there.listed = emptyList()
        runBlocking { standIns.sync(places) }
        assertTrue(records().isEmpty())
        assertFalse(Files.exists(socket(first)))
    }

    @Test
    fun `two lost messages that begin alike are told in two different lines`() {
        val first = step()
        val lines = listOf("tell-1", "tell-2").map { id ->
            carried(there.listed.single(), id)
            write(socket(first), receipt(id, "dropped"))
            JsonScalars.str(there.next().second, "text")
        }
        assertNotEquals(lines.first(), lines.last(), "Claude Code drops a line it had within 30 seconds")
    }

    @Test
    fun `a machine over its rate keeps its own line waiting and not another machine's`() {
        val laptop = RemotePeer("gary", "laptop", transport = "native")
        there.listed += laptop
        there.full = "laptop"
        runBlocking { standIns.sync(places) }
        val sockets = records().associate { JsonScalars.str(it, "name") to socket(it) }
        carried(laptop, "tell-1")
        write(sockets.getValue("gary"), receipt("tell-1", "dropped"))
        assertEquals("laptop", there.next().first)

        carried(there.listed.first(), "tell-2")
        write(sockets.getValue("walk-b"), receipt("tell-2", "dropped"))
        assertEquals(THERE, there.next().first)
    }

    /** A message from [peer] on its way to a session here, by the name `walk-a`. */
    private fun carried(peer: RemotePeer, id: String) =
        standIns.carries(peer, CarriedMessage(id, "walk-a", "is the build green?"))

    /** A receipt as the session here writes one to the socket its message named. */
    private fun receipt(id: String, status: String): JsonObject = buildJsonObject {
        put("msgV", 1)
        put("msg_id", "r-$id-$status")
        put("type", "control")
        put("action", "peer_message_status")
        put("status", status)
        put("orig_msg_id", id)
        put("from", "uds:${dir.resolve("here.sock")}")
    }

    /** Writes [frame] to [socket], and returns once the stand-in read it and closed the connection, which it answers
     *  nothing on. */
    private fun write(socket: Path, frame: JsonObject) = runBlocking {
        val end = withTimeout(WAIT_MS) {
            runInterruptible(Dispatchers.IO) {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                    channel.connect(UnixDomainSocketAddress.of(socket))
                    val line = ByteBuffer.wrap("$frame\n".toByteArray(Charsets.UTF_8))
                    while (line.hasRemaining()) channel.write(line)
                    channel.shutdownOutput()
                    channel.read(ByteBuffer.allocate(1))
                }
            }
        }
        assertEquals(-1, end, "the stand-in closes the connection and writes nothing on it")
    }

    /** One step of the daemon's, and the one stand-in record it leaves. */
    private fun step(): JsonObject {
        runBlocking { standIns.sync(places) }
        return records().single()
    }

    private fun records(): List<JsonObject> = Files.list(sessions).use { it.toList() }
        .filter { it.fileName.toString().endsWith(".json") }
        .mapNotNull { JsonScalars.objectOrNull(Json, Files.readString(it)) }
        .filter { it.containsKey("spliceStandIn") }

    private fun pid(record: JsonObject): Long = checkNotNull(JsonScalars.long(record, "pid"))

    private fun socket(record: JsonObject): Path = Path.of(JsonScalars.str(record, "messagingSocketPath").orEmpty())

    private fun anchors(): List<ProcessHandle> = records().mapNotNull { ProcessHandle.of(pid(it)).orElse(null) }
}
