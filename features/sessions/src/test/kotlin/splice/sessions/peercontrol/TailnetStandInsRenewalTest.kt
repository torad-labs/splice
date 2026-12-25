// A stand-in for a session on another of the owner's machines is only worth listing while it answers. One whose anchor
// was killed, or whose accept loop ended (a daemon briefly out of file descriptors), is made anew on the next step, so
// what a session here writes to the listed socket is read again. The other machine is faked; the registry folder, the
// sockets and the anchors are real, under a temporary folder.
package splice.sessions.peercontrol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

private const val THERE = "build-box"

// The longest a forwarded message, or a killed anchor's end, is waited for.
private const val WAIT_MS = 10_000L

/** One other machine, running one session, and the first message it was posted. */
private class OneSessionThere : TailnetPeerSends {
    private val session = RemotePeer("walk-b", THERE, transport = "native")
    val posted = CompletableDeferred<JsonObject>()

    override suspend fun destination(to: String): PeerDestination = PeerDestination.Here(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted.complete(body)
        return TailnetPeerReply.Answered(202, buildJsonObject { put("status", "accepted") })
    }

    override suspend fun directory(): List<RemotePeer> = listOf(session)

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
    private val there = OneSessionThere()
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
        TailnetStandIns(parts, there, TailnetPeerRows(parts, there))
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
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(socket(second)))
            val line = ByteBuffer.wrap("$message\n".toByteArray(Charsets.UTF_8))
            while (line.hasRemaining()) channel.write(line)
        }
        val body = runBlocking { withTimeout(WAIT_MS) { there.posted.await() } }
        assertEquals("is the build green?", JsonScalars.str(body, "text"))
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
