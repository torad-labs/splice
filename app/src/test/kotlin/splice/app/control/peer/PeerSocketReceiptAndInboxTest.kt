// End-to-end tests over real Unix domain sockets verifying:
// 1. Antigravity (`agy`) native-inbox peers route send receipts through an unlisted return helper so `peer_status`
//    settles to `delivered` with a non-null receipt while replies land on the native UDS inbox.
// 2. Helper-backed (shell) peers can address peers by readable seat alias, receive `delivered` receipts in
//    `GET /api/peers/self/sent/{msgId}`, and receive replies in `GET /api/peers/self/inbox`.
package splice.app.control.peer

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.app.peer.PeerMailbox
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.mcp.McpHarness
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.note.PeerNoteSocket
import splice.sessions.note.PeerTargets
import splice.sessions.peer.helper.HelperSetup
import splice.sessions.peer.helper.HelperStart
import splice.sessions.peer.helper.PeerHelper
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.helper.SocketBind
import splice.sessions.peer.journal.PeerInbox
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.memory.JvmHeap
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import splice.sessions.peer.helper.RunningHelper as BoundHelper

private const val SOCKET_POLL_MS = 10L
private const val SOCKET_WAIT_MS = 5_000L
private const val SELF_SEND_PATH = "/api/peers/self/send"

class PeerSocketReceiptAndInboxTest {
    private val log = LogSink { }
    private val user: String = System.getProperty("user.name")

    private class MapHelpers(private val byName: Map<String, RunningHelper>) : PeerHelpers {
        override suspend fun start(name: String): Long? = byName[name]?.pid

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit

        override fun running(name: String): RunningHelper? = byName[name]
    }

    @Test
    fun `antigravity native peer settles delivered receipt via return helper while replies hit native socket`(
        @TempDir dir: Path,
    ) = testApplication {
        val pid = ProcessHandle.current().pid()
        val owner = checkNotNull(PeerOwnerProcesses().capture(pid))
        val env = SocketEnv(dir, pid)
        env.store.register(
            PeerRequest("agy-peer", dir.toString(), listOf("*"), owner, true, McpHarness.AGY.definition.wire),
            emptySet(),
        )
        env.store.register(PeerRequest("shell-target", dir.toString(), listOf("*")), emptySet())
        assertTrue(env.store.inboxRouting.usesReturnHelper("agy-peer"))
        val returnHelper = startHelper(dir, env.registryDir, env.sockets, "agy-peer", anchor = pid)
        val targetHelper = startHelper(dir, env.registryDir, env.sockets, "shell-target", anchor = pid + 1)
        val nativeSocket = env.sockets.pathFor(pid + 2)
        val nativeServer = assertInstanceOf(SocketBind.Bound::class.java, env.sockets.bind(nativeSocket)).channel
        val records = listOf(
            record("agy-sess", "agy-peer", pid, nativeSocket.toString(), owner.procStart),
            record(
                checkNotNull(env.store.get("shell-target")).sessionId,
                "shell-target",
                pid + 1,
                targetHelper.parts.socket.toString(),
                null,
            ),
        )
        val helpers = MapHelpers(
            mapOf(
                "agy-peer" to RunningHelper(pid, returnHelper.parts.socket.toString()),
                "shell-target" to RunningHelper(pid + 1, targetHelper.parts.socket.toString()),
            ),
        )
        val mount = mountOf(dir, env.store, env.registryDir, records, helpers)
        application { routing { mount.register(this) } }
        try {
            verifyAgyReceiptAndReply(client, env, AgyHandles(returnHelper, targetHelper, nativeServer), records)
        } finally {
            nativeServer.close()
            targetHelper.close()
            returnHelper.close()
        }
    }

    @Test
    fun `shell peer sends by seat alias, receives delivered receipt, and reads reply in inbox`(
        @TempDir dir: Path,
    ) = testApplication {
        val pid = ProcessHandle.current().pid()
        val env = SocketEnv(dir, pid)
        env.store.register(PeerRequest("shell-a", dir.toString(), listOf("*")), emptySet())
        env.store.register(
            PeerRequest("worker-b", dir.toString(), listOf("*"), label = PeerLabel("worker-seat", "worker-seat")),
            emptySet(),
        )
        val helperA = startHelper(dir, env.registryDir, env.sockets, "shell-a", anchor = pid + 10)
        val helperB = startHelper(dir, env.registryDir, env.sockets, "worker-b", anchor = pid + 11)
        val records = listOf(
            record(
                checkNotNull(env.store.get("shell-a")).sessionId,
                "shell-a",
                pid + 10,
                helperA.parts.socket.toString(),
                null,
            ),
            record(
                checkNotNull(env.store.get("worker-b")).sessionId,
                "worker-b",
                pid + 11,
                helperB.parts.socket.toString(),
                null,
            ),
        )
        val helpers = MapHelpers(
            mapOf(
                "shell-a" to RunningHelper(pid + 10, helperA.parts.socket.toString()),
                "worker-b" to RunningHelper(pid + 11, helperB.parts.socket.toString()),
            ),
        )
        val mount = mountOf(dir, env.store, env.registryDir, records, helpers)
        application { routing { mount.register(this) } }
        try {
            verifyShellRoundTrip(client, env, helperA, helperB, records)
        } finally {
            helperB.close()
            helperA.close()
        }
    }

    private data class AgyHandles(
        val returnHelper: BoundHelper,
        val targetHelper: BoundHelper,
        val nativeServer: ServerSocketChannel,
    )

    private suspend fun verifyAgyReceiptAndReply(
        client: HttpClient,
        env: SocketEnv,
        handles: AgyHandles,
        records: List<SessionRecord>,
    ) = coroutineScope {
        val returnJournal = PeerJournal(handles.returnHelper.files.dir, log)
        val targetJournal = PeerJournal(handles.targetHelper.files.dir, log)
        val returnSrv = launch { serveHelper(handles.returnHelper, returnJournal, env.wire, records) }
        val targetSrv = launch { serveHelper(handles.targetHelper, targetJournal, env.wire, records) }
        try {
            val agyKey = Files.readString(env.store.keyFile("agy-peer")).trim()
            val targetKey = Files.readString(env.store.keyFile("shell-target")).trim()
            val sent = postPeer(client, SELF_SEND_PATH, agyKey, """{"to":"shell-target","text":"ping","id":"agy-1"}""")
            assertEquals(HttpStatusCode.Accepted, sent.first, sent.second.toString())
            withTimeout(SOCKET_WAIT_MS) { while (returnJournal.receiptFor("agy-1") == null) delay(SOCKET_POLL_MS) }
            val status = getJson(client, "/api/peers/self/sent/agy-1", agyKey)
            assertEquals("delivered", JsonScalars.str(status, "status"))
            assertEquals("delivered", JsonScalars.str(status["receipt"]?.jsonObject, "status"))
            assertFalse(Files.exists(env.registryDir.resolve("${env.pid}.json")), "return helper must stay unlisted")
            val nativeReply = async { oneFrame(handles.nativeServer) }
            val reply = postPeer(client, SELF_SEND_PATH, targetKey, """{"to":"agy-peer","text":"pong","id":"rep-1"}""")
            assertEquals(HttpStatusCode.Accepted, reply.first, reply.second.toString())
            assertTrue("pong" in nativeReply.await().toString())
        } finally {
            targetSrv.cancel()
            returnSrv.cancel()
        }
    }

    private suspend fun verifyShellRoundTrip(
        client: HttpClient,
        env: SocketEnv,
        helperA: BoundHelper,
        helperB: BoundHelper,
        records: List<SessionRecord>,
    ) = coroutineScope {
        val journalA = PeerJournal(helperA.files.dir, log)
        val journalB = PeerJournal(helperB.files.dir, log)
        val srvA = launch { serveHelper(helperA, journalA, env.wire, records) }
        val srvB = launch { serveHelper(helperB, journalB, env.wire, records) }
        try {
            val keyA = Files.readString(env.store.keyFile("shell-a")).trim()
            val keyB = Files.readString(env.store.keyFile("worker-b")).trim()
            val sent = postPeer(client, SELF_SEND_PATH, keyA, """{"to":"worker-seat","text":"hi worker","id":"sh-1"}""")
            assertEquals(HttpStatusCode.Accepted, sent.first, sent.second.toString())
            withTimeout(SOCKET_WAIT_MS) { while (journalA.receiptFor("sh-1") == null) delay(SOCKET_POLL_MS) }
            val statusA = getJson(client, "/api/peers/self/sent/sh-1", keyA)
            assertEquals("delivered", JsonScalars.str(statusA, "status"))
            assertEquals("delivered", JsonScalars.str(statusA["receipt"]?.jsonObject, "status"))
            val reply = postPeer(client, SELF_SEND_PATH, keyB, """{"to":"shell-a","text":"done here","id":"sh-2"}""")
            assertEquals(HttpStatusCode.Accepted, reply.first, reply.second.toString())
            withTimeout(SOCKET_WAIT_MS) { while (journalA.counts().total < 1L) delay(SOCKET_POLL_MS) }
            val inboxA = getJson(client, "/api/peers/self/inbox?after=0&kinds=message", keyA)
            val messages = inboxA.getValue("items").jsonArray.map { JsonScalars.str(it.jsonObject, "text") }
            assertEquals(listOf("done here"), messages)
        } finally {
            srvB.cancel()
            srvA.cancel()
        }
    }

    private suspend fun serveHelper(
        helper: BoundHelper,
        journal: PeerJournal,
        wire: PeerNoteSocket,
        records: List<SessionRecord>,
    ) {
        val sender = PeerSender(helper.parts.socket.toString(), helper.config.name)
        val inbox = PeerInbox(journal, wire, sender, log)
        val source = object : SessionSource {
            override fun read(): List<SessionRecord> = records

            override fun list(): SessionListing = SessionListing(records)
        }
        helper.server(inbox, PeerTargets(source), Dispatchers.IO, user).serve()
    }

    private fun startHelper(
        dir: Path,
        registryDir: Path,
        sockets: PeerSockets,
        name: String,
        anchor: Long,
    ): BoundHelper {
        val setup = HelperSetup(
            name,
            dir.resolve("settings"),
            dir.resolve("state"),
            listOf(registryDir),
            sockets,
            "test",
            anchor,
        )
        val started = PeerHelper(setup, WallClock(System::currentTimeMillis)).start()
        return assertInstanceOf(HelperStart.Started::class.java, started).helper
    }

    private fun record(
        sessionId: String,
        name: String,
        pid: Long,
        socket: String,
        procStart: String?,
    ): SessionRecord = SessionRecord(
        sessionId = sessionId,
        name = name,
        status = SessionStatus(state = "idle"),
        route = SessionRoute.Unknown,
        availability = SessionAvailability.LIVE,
        process = SessionProcess(pid, "/tmp/repo", null, null, socket, procStart = procStart),
        client = SessionClient("claude-code", "2.1.282", peerProtocol = 1),
    )

    private fun mountOf(
        dir: Path,
        store: PeerStore,
        registryDir: Path,
        records: List<SessionRecord>,
        helpers: PeerHelpers,
    ): PeersMount {
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = records

            override fun list(): SessionListing = SessionListing(records)
        }
        val wire = PeerNoteSocket(Dispatchers.IO, registryDirs = listOf(registryDir))
        val services = PeerServices(helpers, PeerMailbox(store, dir.resolve("state"), log))
        val parts = PeerParts(store, registry, wire, PeerServiceSource { services }, log)
        val guard = ControlGuard(
            key,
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
        return PeersMount(parts, guard)
    }

    private suspend fun postPeer(
        client: HttpClient,
        path: String,
        key: String,
        body: String,
    ): Pair<HttpStatusCode, JsonObject> {
        val response = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return response.status to Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private suspend fun getJson(client: HttpClient, path: String, key: String): JsonObject {
        val response = client.get(path) { header(HttpHeaders.Authorization, "Bearer $key") }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private suspend fun oneFrame(server: ServerSocketChannel): JsonObject = withTimeout(SOCKET_WAIT_MS) {
        val bytes = runInterruptible(Dispatchers.IO) {
            server.accept().use { Channels.newInputStream(it).readAllBytes() }
        }
        Json.parseToJsonElement(bytes.decodeToString().trim().lines().last()).jsonObject
    }

    private inner class SocketEnv(dir: Path, val pid: Long) {
        val store: PeerStore = PeerStore(dir.resolve("settings"))
        val registryDir: Path = Files.createDirectories(dir.resolve("registry"))
        val sockets: PeerSockets = PeerSockets(dir, null, user)
        val wire: PeerNoteSocket = PeerNoteSocket(Dispatchers.IO, registryDirs = listOf(registryDir))
    }
}
