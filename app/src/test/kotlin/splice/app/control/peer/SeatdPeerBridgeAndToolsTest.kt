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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PEER_MCP_ENDPOINT
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.SeatdCommandRunner
import splice.sessions.peercontrol.SeatdExecResult
import splice.sessions.peercontrol.SeatdPeerBridge
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import splice.sessions.testing.PeerRetirementFixture
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.memory.JvmHeap
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class SeatdPeerBridgeAndToolsTest {
    private val log = LogSink { }

    private class FakeSeatdRunner(
        private val handler: (List<String>) -> SeatdExecResult,
    ) : SeatdCommandRunner {
        val commands = mutableListOf<List<String>>()

        override suspend fun run(args: List<String>, timeoutMs: Long): SeatdExecResult {
            commands += args
            return handler(args)
        }
    }

    private class RecordingOutbox : PeerOutbox {
        val sent = mutableListOf<Pair<SessionRecord, PeerSender>>()

        override suspend fun send(
            target: SessionRecord,
            text: String,
            sender: PeerSender,
            msgId: String?,
        ): SendOutcome {
            sent += target to sender
            return SendOutcome.Submitted(msgId ?: "msg-1")
        }

        override suspend fun receipt(
            toAddress: String,
            origMsgId: String,
            status: DeliveryStatus,
            detail: String?,
            sender: PeerSender,
        ): Boolean = false
    }

    @Test
    fun `GET api peers sweeps gone seats and maps Desktop pipe seats to UDS sockets`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        store.register(
            PeerRequest("stale-seat-peer", dir.toString(), listOf("*"), label = PeerLabel("old-seat", "old-seat")),
            emptySet(),
        )
        val runner = FakeSeatdRunner { SeatdExecResult(0, PIPE_LIST_JSON, "") }
        val pipeRecord = socketRecord("local_pipe_99", null, 7788L, "/run/user/1000/cc-socks/7788.sock")
        val mount = mountOf(dir, store, key, MountDeps(SeatdPeerBridge(runner), listOf(pipeRecord)))
        application { routing { mount.register(this) } }

        val reply = client.get("/api/peers") { header(HttpHeaders.Authorization, "Bearer ${key.get()}") }
        assertEquals(HttpStatusCode.OK, reply.status)
        assertNull(store.get("stale-seat-peer"), "peer whose seatd seat disappeared must be retired")

        val peers = Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("peers").jsonArray
        val pipe = peers.single().jsonObject
        assertEquals("repo-claude-pipe", JsonScalars.str(pipe, "seat"))
        assertEquals("cc-7788", JsonScalars.str(pipe, "peerId"))
        assertEquals("local_pipe_99", JsonScalars.str(pipe, "sessionId"))
        assertEquals("native-pipe", JsonScalars.str(pipe, "transport"))
        assertEquals("/run/user/1000/cc-socks/7788.sock", JsonScalars.str(pipe, "socket"))
    }

    @Test
    fun `MCP send_peer_message addresses pipe seats by seat or stable ID over UDS sockets, never seatd messaging`(
        @TempDir dir: Path,
    ) = testApplication {
        val fixture = seedScopedFixture(dir)
        application { routing { fixture.mount.register(this) } }

        val listed = mcpTool(client, fixture.callerKey, "list_peers")
        val peers = listed.getValue("peers").jsonArray.map { it.jsonObject }
        assertTrue(peers.any { JsonScalars.str(it, "seat") == "repo-claude-pipe" })
        assertTrue(
            peers.any { JsonScalars.str(it, "seat") == "worker-seat" && JsonScalars.str(it, "peerId") == "cc-9001" },
        )
        assertFalse(peers.any { JsonScalars.str(it, "seat") == "restricted-seat" }, "out-of-scope seat must be hidden")

        val byName = mcpTool(
            client,
            fixture.callerKey,
            "send_peer_message",
            """{"to":"repo-claude-pipe","text":"check build","id":"pipe-msg-1"}""",
        )
        assertEquals("accepted", JsonScalars.str(byName, "status"))

        val byStableId = mcpTool(
            client,
            fixture.callerKey,
            "send_peer_message",
            """{"to":"cc-7788","text":"second ping","id":"pipe-msg-2"}""",
        )
        assertEquals("accepted", JsonScalars.str(byStableId, "status"))
        assertEquals(2, fixture.outbox.sent.size, "both sends must go through Splice's UDS outbox")
        assertTrue(
            fixture.outbox.sent.all { it.first.process.messagingSocketPath == "/run/user/1000/cc-socks/7788.sock" },
        )
        val forbidden = setOf("inbox", "send-message", "delivery-status")
        assertTrue(
            fixture.runner.commands.none { it.firstOrNull() in forbidden },
            "agent-to-agent sends must NEVER invoke seatd messaging: ${fixture.runner.commands}",
        )
    }

    @Test
    fun `send_peer_message refuses a session-only seat without falling back to seatd messaging`(
        @TempDir dir: Path,
    ) = testApplication {
        val fixture = seedScopedFixture(dir, includePipeSocket = false)
        application { routing { fixture.mount.register(this) } }

        val answer = mcpTool(
            client,
            fixture.callerKey,
            "send_peer_message",
            """{"to":"repo-claude-pipe","text":"hello"}""",
        )
        assertEquals("unavailable", JsonScalars.str(answer, "status"))
        assertTrue(JsonScalars.str(answer, "reason").orEmpty().contains("no Splice peer socket"), answer.toString())
        assertTrue(fixture.outbox.sent.isEmpty())
        assertTrue(fixture.runner.commands.none { it.firstOrNull() in setOf("inbox", "send-message") })
    }

    @Test
    fun `working peer gets one progress digest without waking and ordinary requests still reach the socket`(
        @TempDir dir: Path,
    ) = testApplication {
        val fixture = seedScopedFixture(dir)
        application { routing { fixture.mount.register(this) } }
        val key = fixture.callerKey
        val receiver = Files.readString(fixture.store.keyFile("cc-9001")).trim()
        val path = "/api/peers/self/updates"
        val start = """{"to":"worker-seat","task":"build","revision":"1","text":"started","from":"spoof"}"""
        val end = """{"to":"cc-9001","task":"build","revision":"3","text":"green"}"""
        val first = mcpTool(client, key, "post_peer_update", start)
        assertEquals("recorded", JsonScalars.str(first, "status"))
        assertEquals(false, first["woke"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("recorded", JsonScalars.str(postJson(client, path, key, end).second, "status"))
        assertEquals("duplicate", JsonScalars.str(postJson(client, path, key, end).second, "status"))
        assertEquals("superseded", JsonScalars.str(postJson(client, path, key, start).second, "status"))
        val digest = client.get(path) { header(HttpHeaders.Authorization, "Bearer $receiver") }
        val updates = Json.parseToJsonElement(digest.bodyAsText()).jsonObject.getValue("updates").jsonArray
        val entry = updates.single().jsonObject
        assertEquals("green", JsonScalars.str(entry, "text"))
        assertEquals("cc-worker", JsonScalars.str(entry, "from"))
        assertEquals(2L, JsonScalars.long(entry, "updates"))
        assertTrue(mcpTool(client, key, "read_peer_updates").getValue("updates").jsonArray.isEmpty())
        assertTrue(fixture.outbox.sent.isEmpty())
        assertTrue(fixture.runner.commands.none { it.first() in setOf("inbox", "send-message") })

        val action = """{"to":"repo-claude-pipe","text":"started","id":"next-action"}"""
        assertEquals("accepted", JsonScalars.str(mcpTool(client, key, "send_peer_message", action), "status"))
        val address = fixture.outbox.sent.single().first.process.messagingSocketPath
        assertEquals("/run/user/1000/cc-socks/7788.sock", address)
    }

    @Test
    fun `Desktop aliases share one registered quiet journal and the canonical id keeps the live inbox`(
        @TempDir dir: Path,
    ) = testApplication {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val processes = PeerOwnerProcesses()
        val owner = checkNotNull(processes.capture(ProcessHandle.current().pid()))
        val caller = checkNotNull(processes.capture(ProcessHandle.current().parent().orElseThrow().pid()))
        val oldId = "cc-${owner.pid}"
        store.register(
            PeerRequest("coordinator", dir.toString(), listOf(oldId), caller, true, "claude-code"),
            emptySet(),
        )
        store.register(
            PeerRequest("agy-live", dir.toString(), listOf("*"), owner, true, "antigravity"),
            emptySet(),
        )
        val seats = PIPE_LIST_JSON.replace("7788", owner.pid.toString())
        val bridge = SeatdPeerBridge(FakeSeatdRunner { SeatdExecResult(0, seats, "") })
        val lead = socketRecord("lead", "coordinator", caller.pid, "/tmp/lead.sock")
        val worker = socketRecord("session", "engineer", owner.pid, "/tmp/desktop.sock")
        val records = listOf(
            lead.copy(process = lead.process.copy(procStart = caller.procStart)),
            worker.copy(process = worker.process.copy(procStart = owner.procStart)),
        )
        val outbox = RecordingOutbox()
        val mount = mountOf(dir, store, key, MountDeps(bridge, records, outbox))
        application { routing { mount.register(this) } }
        val sender = Files.readString(store.keyFile("coordinator")).trim()
        val receiver = Files.readString(store.keyFile("agy-live")).trim()
        val listed = mcpTool(client, sender, "list_peers")
        val row = listed.getValue("peers").jsonArray.single().jsonObject
        assertEquals("agy-live", JsonScalars.str(row, "peerId"))
        assertEquals("local_pipe_99", JsonScalars.str(row, "sessionId"))
        assertEquals(true, row.getValue("quietUpdates").jsonPrimitive.booleanOrNull)
        assertTrue(JsonScalars.str(listed, "coordination").orEmpty().contains("post_peer_update"))
        val names = listOf(oldId, "repo-claude-pipe", "local_pipe_99", "engineer", "session", "agy-live")
        names.forEachIndexed { i, to ->
            val body = """{"to":"$to","task":"job","revision":"$i","text":"phase $i"}"""
            val result = mcpTool(client, sender, "post_peer_update", body)
            assertEquals("agy-live", JsonScalars.str(result, "to"), result.toString())
            assertEquals(false, result.getValue("woke").jsonPrimitive.booleanOrNull)
        }
        val updates = mcpTool(client, receiver, "read_peer_updates").getValue("updates").jsonArray
        assertEquals(names.size.toLong(), JsonScalars.long(updates.single().jsonObject, "updates"))
        assertTrue(outbox.sent.isEmpty())
        val action = """{"to":"agy-live","text":"continue","id":"resume-work"}"""
        val receipt = mcpTool(client, sender, "send_peer_message", action)
        assertEquals("accepted", JsonScalars.str(receipt, "status"), receipt.toString())
        assertTrue(JsonScalars.str(receipt, "coordination").orEmpty().contains("read_peer_updates"))
        assertEquals("/tmp/desktop.sock", outbox.sent.single().first.process.messagingSocketPath)
    }

    @Test
    fun `progress honors reachability and a replacement never inherits the previous session's records`(
        @TempDir dir: Path,
    ) = testApplication {
        val fixture = seedScopedFixture(dir)
        application { routing { fixture.mount.register(this) } }
        val store = fixture.store
        val path = "/api/peers/self/updates"
        val body = """{"to":"cc-9001","task":"build","revision":1,"text":"started"}"""
        val outside = body.replace("cc-9001", "cc-worker")
        assertEquals(HttpStatusCode.Forbidden, postJson(client, path, fixture.callerKey, outside).first)
        assertEquals(HttpStatusCode.OK, postJson(client, path, fixture.callerKey, body).first)
        store.revoke("cc-9001")
        store.register(PeerRequest("cc-9001", dir.toString(), listOf("*")), emptySet())
        val key = Files.readString(store.keyFile("cc-9001")).trim()
        val reply = client.get(path) { header(HttpHeaders.Authorization, "Bearer $key") }
        assertTrue(Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("updates").jsonArray.isEmpty())
    }

    @Test
    fun `MCP read, stop, and resume session tools control seats and enforce sendTo scope`(
        @TempDir dir: Path,
    ) = testApplication {
        val fixture = seedScopedFixture(dir)
        application { routing { fixture.mount.register(this) } }

        val status = mcpTool(
            client,
            fixture.callerKey,
            "read_peer_session",
            """{"to":"repo-claude-pipe","statusOnly":true,"capture":true}""",
        )
        val activity = status.getValue("status").jsonObject.getValue("activity").jsonObject
        assertEquals("idle", JsonScalars.str(activity, "state"))
        assertFalse(status.containsKey("screen") || status.containsKey("capture"))
        assertTrue(fixture.runner.commands.none { it.first() in setOf("read-screen", "capture") })

        val readScreen = mcpTool(
            client,
            fixture.callerKey,
            "read_peer_session",
            """{"to":"repo-claude-pipe","since":"prevhash"}""",
        )
        assertEquals("repo-claude-pipe", JsonScalars.str(readScreen, "seat"))
        assertEquals("abc123", JsonScalars.str(readScreen["screen"]?.jsonObject, "hash"))

        val readCapture = mcpTool(
            client,
            fixture.callerKey,
            "read_peer_session",
            """{"to":"cc-7788","capture":true,"lines":50}""",
        )
        assertEquals("scrollback line", JsonScalars.str(readCapture["capture"]?.jsonObject, "text"))

        for (toolName in listOf("read_peer_session", "stop_peer_session", "resume_peer_session")) {
            val denied = mcpTool(client, fixture.callerKey, toolName, """{"to":"restricted-seat"}""")
            assertEquals("the target is outside this peer's sendTo", JsonScalars.str(denied, "error"), toolName)
        }

        val stopped = mcpTool(client, fixture.callerKey, "stop_peer_session", """{"to":"worker-seat"}""")
        assertEquals("worker-seat", JsonScalars.str(stopped, "stopped"))
        assertEquals("cc-9001", JsonScalars.str(stopped, "retired"))
        assertNull(fixture.store.get("cc-9001"), "stopped peer must be retired from store")

        val resumed = mcpTool(
            client,
            fixture.callerKey,
            "resume_peer_session",
            """{"to":"worker-seat","session":"sess-42"}""",
        )
        assertEquals("worker-seat", JsonScalars.str(resumed, "resumed"))
        assertEquals("sess-42", JsonScalars.str(resumed, "session"))
    }

    @Test
    fun `POST api peers prune previews and removes stale persistent peers while keeping fresh ones`(
        @TempDir dir: Path,
    ) = testApplication {
        val now = System.currentTimeMillis()
        val oldClock = Clock.fixed(Instant.ofEpochMilli(now - TimeUnit.DAYS.toMillis(20)), ZoneOffset.UTC)
        val settings = dir.resolve("settings")
        PeerStore(settings, clock = oldClock).register(
            PeerRequest("ancient-peer", dir.toString(), listOf("*")),
            emptySet(),
        )
        val store = PeerStore(settings)
        store.register(PeerRequest("fresh-peer", dir.toString(), listOf("*")), emptySet())
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val mount = mountOf(dir, store, key, MountDeps())
        application { routing { mount.register(this) } }

        val preview = postJson(client, "/api/peers/prune", key.get(), """{"staleDays":7,"dryRun":true}""")
        assertEquals(HttpStatusCode.OK, preview.first)
        assertEquals(listOf("ancient-peer"), preview.second.getValue("pruned").jsonArray.map(JsonScalars::strOrEmpty))
        assertEquals(true, preview.second["dryRun"]?.jsonPrimitive?.booleanOrNull)
        assertNotNull(store.get("ancient-peer"), "dryRun must not revoke peers")

        val applied = postJson(client, "/api/peers/prune", key.get(), """{"staleDays":7,"purge":true}""")
        assertEquals(HttpStatusCode.OK, applied.first)
        assertEquals(listOf("ancient-peer"), applied.second.getValue("pruned").jsonArray.map(JsonScalars::strOrEmpty))
        assertNull(store.get("ancient-peer"))
        assertNotNull(store.get("fresh-peer"), "fresh persistent peer must stay registered")
    }

    @Test
    fun `PeerRetirementFixture retires dead seats when seatd is reachable and keeps them when unreachable`(
        @TempDir dir: Path,
    ) = runBlocking {
        val store = PeerStore(dir)
        store.register(
            PeerRequest("seat-bound", dir.toString(), listOf("*"), label = PeerLabel("live-seat", "live-seat")),
            emptySet(),
        )
        val downBridge = SeatdPeerBridge(FakeSeatdRunner { SeatdExecResult(4, "", "daemon unreachable") })
        assertTrue(PeerRetirementFixture(store, log, downBridge).sweep().isEmpty())
        assertNotNull(store.get("seat-bound"), "unreachable seatd must not revoke live registrations")

        val emptyBridge = SeatdPeerBridge(
            FakeSeatdRunner { SeatdExecResult(0, """{"ok":true,"command":"list","result":{"seats":[]}}""", "") },
        )
        assertEquals(listOf("seat-bound"), PeerRetirementFixture(store, log, emptyBridge).sweep())
        assertNull(store.get("seat-bound"))
    }

    private suspend fun seedScopedFixture(dir: Path, includePipeSocket: Boolean = true): ScopedFixture {
        val store = PeerStore(dir.resolve("settings"))
        val key = MgmtKey(StatePaths(baseOverride = dir.resolve("control")))
        val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
        store.register(
            PeerRequest(
                name = "cc-worker",
                cwd = dir.toString(),
                sendTo = listOf("repo-claude-pipe", "cc-7788", "worker-seat"),
                owner = owner,
                nativeInbox = true,
                harness = "claude-code",
                label = PeerLabel("lead-seat", "lead-seat"),
            ),
            emptySet(),
        )
        store.register(
            PeerRequest("cc-9001", dir.toString(), listOf("*"), label = PeerLabel("worker-seat", "worker-seat")),
            emptySet(),
        )
        val records = buildList {
            val caller = socketRecord("caller-sess", "cc-worker", owner.pid, "/run/user/1000/cc-socks/caller.sock")
            add(caller.copy(process = caller.process.copy(procStart = owner.procStart)))
            if (includePipeSocket) {
                add(socketRecord("local_pipe_99", null, 7788L, "/run/user/1000/cc-socks/7788.sock"))
            }
        }
        val runner = FakeSeatdRunner(::multiSeatHandler)
        val outbox = RecordingOutbox()
        val mount = mountOf(dir, store, key, MountDeps(SeatdPeerBridge(runner), records, outbox))
        val callerKey = Files.readString(store.keyFile("cc-worker")).trim()
        return ScopedFixture(store, mount, callerKey, outbox, runner)
    }

    private fun multiSeatHandler(args: List<String>): SeatdExecResult {
        val cmd = args.first()
        if (cmd == "status") {
            val body = """{"ok":true,"command":"status","result":{"seat":"${args[1]}","activity":{"state":"idle"}}}"""
            return SeatdExecResult(0, body, "")
        }
        val fixed = FIXED_MULTI_SEAT_REPLIES[cmd]
        return if (fixed != null) SeatdExecResult(0, fixed, "") else SeatdExecResult(4, "", "unexpected $args")
    }

    private fun socketRecord(sessionId: String, name: String?, pid: Long, socket: String): SessionRecord =
        SessionRecord(
            sessionId = sessionId,
            name = name,
            status = SessionStatus(state = "idle"),
            route = SessionRoute.Unknown,
            availability = SessionAvailability.LIVE,
            process = SessionProcess(pid, "/tmp/repo", null, null, socket),
            client = SessionClient("claude-code", "2.1.282", peerProtocol = 1),
        )

    private data class MountDeps(
        val bridge: SeatdPeerBridge? = null,
        val records: List<SessionRecord> = emptyList(),
        val outbox: PeerOutbox? = null,
    )

    private fun mountOf(dir: Path, store: PeerStore, key: MgmtKey, deps: MountDeps): PeersMount {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = deps.records

            override fun list(): SessionListing = SessionListing(deps.records)
        }
        val services = PeerServices(null, PeerMailbox(store, dir.resolve("state"), log))
        val parts = PeerParts(store, registry, deps.outbox, PeerServiceSource { services }, log, seatd = deps.bridge)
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

    private suspend fun postJson(
        client: HttpClient,
        path: String,
        bearer: String,
        body: String,
    ): Pair<HttpStatusCode, JsonObject> {
        val response = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $bearer")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return response.status to Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private suspend fun mcpTool(client: HttpClient, key: String, name: String, args: String = "{}"): JsonObject {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""
        val (_, reply) = postJson(client, PEER_MCP_ENDPOINT, key, body)
        val content = reply.getValue("result").jsonObject.getValue("content").jsonArray.single().jsonObject
        return Json.parseToJsonElement(content.getValue("text").jsonPrimitive.content).jsonObject
    }

    private data class ScopedFixture(
        val store: PeerStore,
        val mount: PeersMount,
        val callerKey: String,
        val outbox: RecordingOutbox,
        val runner: FakeSeatdRunner,
    )
}

private const val PIPE_LIST_JSON: String =
    """{"ok":true,"command":"list","result":{"seats":[""" +
        """{"seat":"repo-claude-pipe","pid":7788,"exited":false,"workDir":"/tmp/repo",""" +
        """"activity":"idle","io":"pipe","hostSession":"local_pipe_99"}""" +
        """]}}"""

private const val MULTI_SEAT_LIST_JSON: String =
    """{"ok":true,"command":"list","result":{"seats":[""" +
        """{"seat":"lead-seat","pid":9000,"exited":false,"workDir":"/tmp/repo","activity":"working"},""" +
        """{"seat":"repo-claude-pipe","pid":7788,"exited":false,"workDir":"/tmp/repo",""" +
        """"activity":"idle","io":"pipe","hostSession":"local_pipe_99"},""" +
        """{"seat":"worker-seat","pid":9001,"exited":false,"workDir":"/tmp/repo","activity":"working"},""" +
        """{"seat":"restricted-seat","pid":9002,"exited":false,"workDir":"/tmp/other","activity":"idle"}""" +
        """]}}"""

private val FIXED_MULTI_SEAT_REPLIES: Map<String, String> = mapOf(
    "list" to MULTI_SEAT_LIST_JSON,
    "read-screen" to """{"ok":true,"command":"readScreen","result":{"frame":"prompt>","hash":"abc123"}}""",
    "capture" to """{"ok":true,"command":"capture","result":{"text":"scrollback line"}}""",
    "stop" to """{"ok":true,"command":"stop","result":{"stopped":true}}""",
    "resume" to """{"ok":true,"command":"resume","result":{"resumed":true}}""",
)
