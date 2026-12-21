// Stand-ins for the sessions on the owner's other machines (docs/peers.md, "Sessions on your other machines"): with
// `[share] enabled`, each live remote session the lists show gets a record in the shared registry, under the name the
// lists show it by and marked as a stand-in, and a socket of the daemon's, so Claude Code's own ListAgents lists it.
// A message a session here writes to that socket goes on to the session it stands for, as from the session that wrote
// it; a message from a remote sender names its stand-in's socket, so a native reply goes back; splice's own registry
// read never lists a stand-in; and one whose session leaves the directory is removed, record, key file and socket.
// The other machines are faked; the registry, the sockets and the anchors are real, under a temporary folder.
//
// Plain Claude Code sessions (Dec 21, 2026, door-network decision 8's addendum): one elsewhere gets a stand-in under
// its own session name, and what it is sent names its session id there; a plain session here that writes to a stand-in
// goes as its session name with its session id, never as a shell; and a reply through the stand-in of a plain session
// that wrote from elsewhere goes back to that session's id.
package splice.app.control.peer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.StandInPlaces
import splice.sessions.peercontrol.TailnetPeerRows
import splice.sessions.peercontrol.TailnetPeerSends
import splice.sessions.peercontrol.TailnetStandIns
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.share.client.PeerDestination
import splice.share.client.RemotePeer
import splice.share.client.TailnetPeerReply
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.LifecycleScope
import splice.upstream.memory.JvmHeap
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue

private const val HERE_SESSION = "walk-a"
private const val THERE_SESSION = "walk-b"
private const val THERE = "build-box"
private const val HERE_ID = "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b"
private const val HERE_NAME = "fix the flaky test"
private const val THERE_NAME = "can we please check the storage"
private const val THERE_ID = "5b7e19c4-2d8a-4f61-a3e0-9c4d7b2e8f15"

/** The other machines: the sessions they list, and the message one of them was posted. */
private class StandInMachines(sessions: List<RemotePeer>) : TailnetPeerSends {
    val listed = ConcurrentLinkedQueue(sessions)
    val posted = CompletableDeferred<Pair<String, JsonObject>>()

    override suspend fun destination(to: String): PeerDestination = PeerDestination.Here(to)

    override suspend fun send(machine: String, body: JsonObject): TailnetPeerReply {
        posted.complete(machine to body)
        return TailnetPeerReply.Answered(202, buildJsonObject { put("status", "accepted") })
    }

    override suspend fun directory(): List<RemotePeer> = listed.toList()

    override suspend fun remote(query: String): List<RemotePeer> = listed.filter { it.answers(query) }

    override fun heard(peer: RemotePeer) {
        if (listed.none { it.key == peer.key }) listed += peer
    }
}

/** The session here a remote message reaches: who it was told it came from, and where a reply would go. */
private class StandInSessionHere : PeerOutbox {
    val from = CompletableDeferred<PeerSender>()

    override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?): SendOutcome {
        from.complete(sender)
        return SendOutcome.Submitted(msgId ?: "m-1")
    }

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean = false
}

class TailnetStandInsTest {
    private val log = LogSink { }
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a remote session gets a stand-in Claude Code lists, which forwards what it is sent and goes with it`(
        @TempDir dir: Path,
    ) {
        val machines = StandInMachines(listOf(RemotePeer(THERE_SESSION, THERE, transport = "native")))
        val world = World(dir, machines)
        runBlocking { world.standIns.sync(world.places) }
        val record = world.standInRecords().single()
        assertEquals(THERE_SESSION, JsonScalars.str(record, "name"), "$record")
        assertEquals(THERE, JsonScalars.str(record, "spliceStandIn"), "$record")
        val socket = Path.of(JsonScalars.str(record, "messagingSocketPath").orEmpty())
        assertTrue(Files.exists(socket), "its socket is up: $socket")
        assertFalse(
            world.registry.read().any { it.name == THERE_SESSION },
            "splice's own registry read lists no stand-in",
        )

        write(socket, frame(world.senderSocket, "m-7", "is the build green?"))
        val (machine, body) = runBlocking { withTimeout(FORWARD_WAIT_MS) { machines.posted.await() } }
        assertEquals(THERE, machine)
        assertEquals(THERE_SESSION, JsonScalars.str(body, "to"))
        assertEquals(HERE_SESSION, JsonScalars.str(body, "from"))
        assertEquals(HERE_ID, JsonScalars.str(body, "fromSession"), "a plain session here goes with its id")
        assertEquals("is the build green?", JsonScalars.str(body, "text"))
        assertEquals("m-7", JsonScalars.str(body, "id"))

        machines.listed.clear()
        runBlocking { world.standIns.sync(world.places) }
        assertTrue(world.standInRecords().isEmpty(), "its record went with it")
        assertFalse(Files.exists(socket), "and its socket")
        world.close()
    }

    @Test
    fun `a seat no send reaches gets no stand-in, and one a send reaches does`(@TempDir dir: Path) {
        val machines = StandInMachines(
            listOf(
                RemotePeer("watcher", THERE, transport = "session-only"),
                RemotePeer(THERE_SESSION, THERE, transport = "native-pipe"),
            ),
        )
        val world = World(dir, machines)
        runBlocking { world.standIns.sync(world.places) }
        val names = world.standInRecords().map { JsonScalars.str(it, "name") }
        assertEquals(listOf(THERE_SESSION), names, "only the session a message can reach is listed")
        world.close()
    }

    @Test
    fun `a message from another machine names its sender's stand-in, so a native reply goes back`(
        @TempDir dir: Path,
    ) {
        val machines = StandInMachines(emptyList())
        val world = World(dir, machines)
        val inbox = StandInSessionHere()
        val mount = PeersMount(world.parts(inbox), guard(dir, world.store), tailnet = machines)
        mount.startStandIns()
        val body = Json.parseToJsonElement("""{"from":"gary","to":"$HERE_SESSION","text":"green"}""").jsonObject
        val answer = runBlocking { mount.sharePeers.send(THERE, body) }
        assertEquals(202, answer.status, "${answer.body}")
        val from = runBlocking { withTimeout(FORWARD_WAIT_MS) { inbox.from.await() } }
        assertEquals("gary", from.name)
        val record = world.standInRecords().single { JsonScalars.str(it, "name") == "gary" }
        assertEquals("uds:${JsonScalars.str(record, "messagingSocketPath")}", from.replyFrom)
        world.close()
        assertTrue(world.standInRecords().isEmpty(), "the daemon's stop removes every stand-in")
    }

    @Test
    fun `a plain session elsewhere gets a stand-in under its own name, and what it is sent goes to its id`(
        @TempDir dir: Path,
    ) {
        val desktop = RemotePeer(THERE_NAME, THERE, transport = "native", sessionId = THERE_ID)
        val machines = StandInMachines(listOf(desktop))
        val world = World(dir, machines, hereName = HERE_NAME)
        runBlocking { world.standIns.sync(world.places) }
        val record = world.standInRecords().single()
        assertEquals(THERE_NAME, JsonScalars.str(record, "name"), "$record")
        val socket = Path.of(JsonScalars.str(record, "messagingSocketPath").orEmpty())

        write(socket, frame(world.senderSocket, "m-8", "how full is the disk?"))
        val (machine, body) = runBlocking { withTimeout(FORWARD_WAIT_MS) { machines.posted.await() } }
        assertEquals(THERE, machine)
        assertEquals(THERE_ID, JsonScalars.str(body, "to"), "the session there is named by its id")
        assertEquals(HERE_NAME, JsonScalars.str(body, "from"), "the plain session here by its own name, not shell")
        assertEquals(HERE_ID, JsonScalars.str(body, "fromSession"))
        world.close()
    }

    @Test
    fun `a plain session's message names its stand-in, and a native reply to it goes to that session's id`(
        @TempDir dir: Path,
    ) {
        val machines = StandInMachines(emptyList())
        val world = World(dir, machines)
        val inbox = StandInSessionHere()
        val mount = PeersMount(world.parts(inbox), guard(dir, world.store), tailnet = machines)
        mount.startStandIns()
        val sent = """{"from":"$THERE_NAME","fromSession":"$THERE_ID","to":"$HERE_SESSION","text":"it is full"}"""
        val answer = runBlocking { mount.sharePeers.send(THERE, Json.parseToJsonElement(sent).jsonObject) }
        assertEquals(202, answer.status, "${answer.body}")
        val from = runBlocking { withTimeout(FORWARD_WAIT_MS) { inbox.from.await() } }
        assertEquals(THERE_NAME, from.name)
        val record = world.standInRecords().single { JsonScalars.str(it, "name") == THERE_NAME }
        val socket = JsonScalars.str(record, "messagingSocketPath").orEmpty()
        assertEquals("uds:$socket", from.replyFrom)

        write(Path.of(socket), frame(world.senderSocket, "m-9", "clear the cache"))
        val (machine, body) = runBlocking { withTimeout(FORWARD_WAIT_MS) { machines.posted.await() } }
        assertEquals(THERE, machine)
        assertEquals(THERE_ID, JsonScalars.str(body, "to"))
        world.close()
    }

    /** One daemon's peer parts over [dir]: a registry holding the session [hereName], and stand-ins on. */
    private inner class World(
        dir: Path,
        private val machines: StandInMachines,
        private val hereName: String = HERE_SESSION,
    ) {
        private val sessions: Path = Files.createDirectories(dir.resolve("sessions"))
        val senderSocket: Path = dir.resolve("cc-socks/here.sock")
        val store = PeerStore(dir.resolve("settings"))
        val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
        private val scope = LifecycleScope(Dispatchers.IO)
        val places = StandInPlaces(
            listOf(sessions),
            PeerSockets(Files.createDirectories(dir.resolve("run")), null, System.getProperty("user.name").orEmpty()),
            dir.toString(),
            HelperLog(dir.resolve("stand-ins.log"), WallClock { 0L }),
            System.getProperty("user.name").orEmpty(),
            scope,
        )
        private val partsHere = parts(StandInSessionHere())
        private val rows = TailnetPeerRows(partsHere, machines)
        val standIns = TailnetStandIns(partsHere, machines, rows)

        init {
            val pid = ProcessHandle.current().pid()
            Files.writeString(sessions.resolve("$pid.json"), registration(pid, senderSocket, hereName))
        }

        fun parts(outbox: PeerOutbox): PeerParts {
            val services = PeerServices(shareEnabled = true, standIns = places)
            return PeerParts(store, registry, outbox, PeerServiceSource { services }, log)
        }

        /** The stand-in records in the registry folder, as Claude Code reads them. */
        fun standInRecords(): List<JsonObject> = Files.list(sessions).use { files ->
            files.filter { it.fileName.toString().endsWith(".json") }.toList()
                .mapNotNull { JsonScalars.objectOrNull(json, Files.readString(it)) }
                .filter { it.containsKey("spliceStandIn") }
        }

        /** The daemon's stop: its scope ends, and every stand-in kept in it goes with it. */
        fun close() {
            runBlocking { checkNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }
    }

    private fun registration(pid: Long, socket: Path, name: String): String = buildJsonObject {
        put("pid", pid)
        put("sessionId", HERE_ID)
        put("name", name)
        put("kind", "interactive")
        put("version", "2.1.310")
        put("peerProtocol", 1)
        put("messagingSocketPath", socket.toString())
    }.toString()

    /** A message as Claude Code's SendMessage writes one, from the session whose socket is [from]. */
    private fun frame(from: Path, id: String, text: String): String = buildJsonObject {
        put("msgV", 1)
        put("msg_id", id)
        put("type", "user")
        put("priority", "next")
        put("from", "uds:$from")
        put(
            "message",
            buildJsonObject {
                put("role", "user")
                val envelope = "<cross-session-message from=\"uds:$from\" from-name=\"$HERE_SESSION\">"
                put("content", "$envelope\n$text\n</cross-session-message>")
            },
        )
    }.toString() + "\n"

    private fun write(socket: Path, line: String) {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(socket))
            channel.write(ByteBuffer.wrap(line.toByteArray(Charsets.UTF_8)))
        }
    }

    private fun guard(dir: Path, store: PeerStore) = ControlGuard(
        MgmtKey(StatePaths(baseOverride = dir.resolve("control"))),
        ControlAudit(log),
        log,
        HeapIngress(
            JvmHeap.budget,
            { Knob.MAX_REQUEST_BYTES.count().toInt() },
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            readIdleMs = { Knob.INGRESS_READ_IDLE_MS.count() },
        ),
        peers = store,
    )
}

// The longest a forwarded or delivered message is waited for.
private const val FORWARD_WAIT_MS = 10_000L
