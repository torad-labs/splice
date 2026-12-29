// What another machine answers a message is read from its HTTP status, and the words of a refusal only when it gives
// any: a refusal without a sentence is still a refusal, for the writer here of a message through a stand-in and for the
// line that tells a session there that its message was lost. A machine that goes on answering "over the send rate"
// is given up on after a while, so the next line for it gets its turn.
//
// The other machine is faked; the registry folder, the stand-in's socket and its anchor are real, under a temporary
// folder.
package splice.sessions.peercontrol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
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

// The longest a message, a line or a log entry is waited for.
private const val ANSWER_WAIT_MS = 10_000L

// More posts than two lines make, each asked again until it is given up on.
private const val POSTS_READ = 200

/** Another machine with one session, which answers every message with [answer]; it holds few posts nobody read. */
private class AnsweringMachine(private val answer: TailnetPeerReply) : TailnetPeerSends {
    val session = RemotePeer("walk-b", "build-box", transport = "native")
    val posted = Channel<JsonObject>(Channel.BUFFERED)

    override suspend fun destination(to: String): PeerDestination = PeerDestination.Here(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted.send(body)
        return answer
    }

    override suspend fun directory(): List<RemotePeer> = listOf(session)

    override suspend fun remote(query: String): List<RemotePeer> = directory().filter { it.answers(query) }

    override fun heard(peer: RemotePeer) = Unit
}

/** The receipts the sessions here were sent, as `<message id> <status>: <detail>`. */
private class ReceiptsHere : PeerOutbox {
    val told = Channel<String>(Channel.UNLIMITED)

    override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?): SendOutcome =
        SendOutcome.Submitted(msgId.orEmpty())

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean {
        told.send("$origMsgId ${status.wire}: $detail")
        return true
    }
}

class TailnetRefusedTest {
    @TempDir
    lateinit var dir: Path

    private val scope = LifecycleScope(Dispatchers.IO)
    private val here = ReceiptsHere()
    private val logged = Channel<String>(Channel.UNLIMITED)
    private val sessions by lazy { Files.createDirectories(dir.resolve("sessions")) }

    @AfterEach
    fun stop() = runBlocking {
        checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        records().forEach { record ->
            ProcessHandle.of(checkNotNull(JsonScalars.long(record, "pid"))).ifPresent { it.destroy() }
        }
    }

    @Test
    fun `a message the other machine refuses without a sentence is receipted to its writer as refused`() {
        val there = AnsweringMachine(answered(502) { put("error", false) })
        standIns(there)

        write(message("m-7"))

        assertEquals("m-7 refused: HTTP 502", here.told.tryReceive().getOrNull())
    }

    @Test
    fun `a lost message's line the other machine refuses without a sentence is not logged as told`() {
        val there = AnsweringMachine(answered(503) { put("error", 42) })
        lose(standIns(there), there, "tell-1")

        assertEquals("$NOT_TOLD: HTTP 503\n", nextLoss())
    }

    @Test
    fun `a line its machine never has room for is given up on, and the next one gets its turn`() {
        val there = AnsweringMachine(answered(429) { put("error", "over the send rate") })
        val standIns = standIns(there)
        lose(standIns, there, "tell-1")
        lose(standIns, there, "tell-2")

        val lines = mutableSetOf<String>()
        runBlocking {
            withTimeout(ANSWER_WAIT_MS) {
                repeat(POSTS_READ) {
                    if (lines.size < 2) lines += JsonScalars.str(there.posted.receive(), "text").orEmpty()
                }
            }
        }

        assertEquals(2, lines.size, "only $lines was ever sent")
        repeat(2) { assertEquals("$NOT_TOLD: over the send rate\n", nextLoss()) }
    }

    private fun answered(status: Int, body: JsonObjectBuilder.() -> Unit) =
        TailnetPeerReply.Answered(status, buildJsonObject(body))

    /** The stand-ins for [there]'s one session, made. */
    private fun standIns(there: AnsweringMachine): TailnetStandIns {
        val user = System.getProperty("user.name").orEmpty()
        val places = StandInPlaces(
            listOf(sessions),
            PeerSockets(Files.createDirectories(dir.resolve("run")), null, user),
            dir.toString(),
            HelperLog(dir.resolve("stand-ins.log"), WallClock { 0L }),
            user,
            scope,
        )
        val services = PeerServices(shareEnabled = true, standIns = places)
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        val store = PeerStore(dir.resolve("settings"))
        val log = LogSink { if ("its message was lost" in it) logged.trySend(it) }
        val parts = PeerParts(store, registry, here, PeerServiceSource { services }, log)
        // room comes at once, so a test takes as long as the asking does
        val standIns = TailnetStandIns(parts, there, TailnetPeerRows(parts, there), waiter = Waiter { yield() })
        runBlocking { standIns.sync(places) }
        return standIns
    }

    /** A message from [there]'s session that a session here dropped. */
    private fun lose(standIns: TailnetStandIns, there: AnsweringMachine, id: String) {
        standIns.carries(there.session, CarriedMessage(id, "walk-a", "is the build green?"))
        write(
            buildJsonObject {
                put("msgV", 1)
                put("msg_id", "r-$id")
                put("type", "control")
                put("action", "peer_message_status")
                put("status", "dropped")
                put("orig_msg_id", id)
                put("from", "uds:${dir.resolve("here.sock")}")
            },
        )
    }

    /** A message as a session here writes one. */
    private fun message(id: String): JsonObject = buildJsonObject {
        val from = "uds:${dir.resolve("here.sock")}"
        put("msgV", 1)
        put("msg_id", id)
        put("type", "user")
        put("priority", "next")
        put("from", from)
        putJsonObject("message") {
            put("role", "user")
            val envelope = "<cross-session-message from=\"$from\" from-name=\"walk-a\">"
            put("content", "$envelope\nis the build green?\n</cross-session-message>")
        }
    }

    /** Writes [frame] to the one stand-in's socket, and returns once it was handled and the connection closed. */
    private fun write(frame: JsonObject) = runBlocking {
        val socket = Path.of(JsonScalars.str(records().single(), "messagingSocketPath").orEmpty())
        val end = withTimeout(ANSWER_WAIT_MS) {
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
        assertEquals(-1, end, "the stand-in answers nothing on the connection")
    }

    /** The next line the log gets of a lost message. */
    private fun nextLoss(): String = runBlocking { withTimeout(ANSWER_WAIT_MS) { logged.receive() } }

    private fun records(): List<JsonObject> = Files.list(sessions).use { it.toList() }
        .filter { it.fileName.toString().endsWith(".json") }
        .mapNotNull { JsonScalars.objectOrNull(Json, Files.readString(it)) }
}

private const val NOT_TOLD = "[peers] walk-b@build-box could not be told its message was lost"
