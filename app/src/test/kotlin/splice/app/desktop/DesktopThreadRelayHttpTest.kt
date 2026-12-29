package splice.app.desktop

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.config.UserHome
import splice.core.util.LogSink
import splice.desktop.steer.DesktopDeliveryTiming
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ReceiptOutcome
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

internal class DesktopThreadRelayHttpTest : DesktopSteerHttpFixture() {
    private class ProjectThreadFixture(val peer: DesktopPeerFixture, val store: PeerStore) {
        val main = "local_${UUID.randomUUID()}"
        val mainCli = UUID.randomUUID().toString()
        val thread = peer.chatFile.fileName.toString().removeSuffix(".json")
        val dir: Path = peer.chatFile.resolveSibling(thread.removePrefix("local_").take(8))
        val audit: Path = dir.resolve("audit.jsonl")
        val journal: Path = peer.peerDir.resolve("journal.jsonl")

        fun writeParent(space: String = "space-123") {
            Files.writeString(
                peer.chatFile.resolveSibling("$main.json"),
                """{"sessionId":"$main","cliSessionId":"$mainCli","sessionType":"main_chat",""" +
                    """"spaceId":"$space","hostLoopMode":true,"isArchived":false}""",
            )
        }

        fun delivery(mailbox: PeerMailbox = peer.mailbox) = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { mailbox },
            log = LogSink {},
            store = store,
            timing = DesktopDeliveryTiming(receiptWaitMs = 50L, steerStatusPollMs = 20L, unknownAuditWaitMs = 250L),
        )

        fun input(
            text: String,
            from: String = main,
            uuid: String = "in-thread",
            time: String = "2026-12-20T01:01:01Z",
        ) = buildJsonObject {
            put("type", "user")
            put("uuid", uuid)
            put("timestamp", time)
            put("origin", buildJsonObject { put("kind", "peer"); put("from", from) })
            val content = "<cross-session-message from=\"$from\">\n$text\n</cross-session-message>"
            put("message", buildJsonObject { put("content", content) })
        }.toString() + "\n"
    }

    private suspend fun threadFixture(): ProjectThreadFixture {
        val peer = desktopPeerFixture(tempDir.resolve("thread-state"), tempDir.resolve("thread-xdg"))
        val fixture = ProjectThreadFixture(peer, PeerStore(tempDir.resolve("thread-settings")))
        val cwd = Files.createDirectories(fixture.dir.resolve("host-cwd"))
        fixture.store.register(PeerRequest(peer.dpPeer, cwd = cwd.toString(), sendTo = listOf("*")), emptySet())
        Files.writeString(
            peer.chatFile,
            """{"sessionId":"${fixture.thread}","cliSessionId":"${peer.cliId}","spaceId":"space-123",""" +
                """"mainChatSessionId":"${fixture.main}","hostLoopMode":true,"isArchived":false}""",
        )
        Files.writeString(peer.chatFile.resolveSibling("spaces.json"), """{"spaces":[{"id":"space-123"}]}""")
        fixture.writeParent()
        val journal = Files.readString(fixture.journal)
            .replace(""""name":"eli"""", """"name":"Display Title","claimedName":"eli"""")
        Files.writeString(fixture.journal, journal)
        return fixture
    }

    @Test
    fun `only the recorded main can dispatch verified mail and only the target command start delivers it`() =
        UserHome.within(tempDir.resolve("thread-home")) {
            testApplication {
                val fx = threadFixture()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun poll(session: String, extra: String = "") = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"$session","turn":"t1","timeout_ms":100$extra}""")
                    }
                    val held = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42") { status, reason ->
                        held += status to reason
                        ReceiptOutcome.SENT
                    }
                    delivery.deliver(fx.peer.dpPeer, "msg-idle", "eli", "Wake up", null)
                    withTimeout(5_000L) { while (held.isEmpty()) yield() }
                    assertEquals(DeliveryStatus.HELD, held.first().first)
                    assertTrue(held.first().second.orEmpty().contains("main chat"))
                    assertEquals(HttpStatusCode.NoContent, poll(fx.peer.cliId).status)
                    fx.writeParent("unrelated")
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli).status)
                    fx.writeParent()
                    val dispatch = Json.parseToJsonElement(poll(fx.mainCli).bodyAsText()).jsonObject
                    assertEquals(fx.thread, dispatch.getValue("thread").jsonPrimitive.content)
                    val text = dispatch.getValue("text").jsonPrimitive.content
                    assertEquals("Message from the session eli (mail msg-busy):\n\nPlease review PR #42", text)
                    val id = dispatch.getValue("id")
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli, ""","id":$id,"refused":false""").status)
                    assertEquals(HttpStatusCode.NoContent, poll(fx.mainCli).status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, fx.input(text) + start + "\n")
                    withTimeout(5_000L) { while (fx.peer.mailbox.readCursor(fx.peer.dpPeer) < 1) yield() }
                    assertEquals(DeliveryStatus.DELIVERED, held.last().first)
                    val next = Json.parseToJsonElement(poll(fx.mainCli).bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `recovered thread mail survives refusal without retry on the same turn or bypassing an unverified row`() =
        UserHome.within(tempDir.resolve("thread-recovery")) {
            testApplication {
                val fx = threadFixture()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request(turn: String, extra: String = "") = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"$turn","timeout_ms":500$extra}""")
                    }
                    delivery.startRecovery()
                    val first = Json.parseToJsonElement(request("initial").bodyAsText()).jsonObject
                    request("initial", ""","id":${first["id"]},"refused":true""")
                    assertEquals(HttpStatusCode.NoContent, request("initial").status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val valid = Files.readString(fx.journal)
                    Files.writeString(fx.journal, valid.replace("registered", "unknown"))
                    assertEquals(HttpStatusCode.NoContent, request("later").status)
                    Files.writeString(fx.journal, valid)
                    val next = Json.parseToJsonElement(request("later").bodyAsText()).jsonObject
                    assertEquals(first["text"], next["text"])
                    assertTrue(first["id"] != next["id"])
                }
            }
        }

    @Test
    fun `restart before the first audit row never reissues a lost handoff and still sees the late start`() =
        UserHome.within(tempDir.resolve("thread-in-flight")) {
            lateinit var fx: ProjectThreadFixture
            lateinit var text: String
            testApplication {
                fx = threadFixture()
                fx.delivery().use { first ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = first.threads)
                    routing { rig.routes.register(this) }
                    first.startRecovery()
                    val sent = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"old","timeout_ms":750}""")
                    }
                    assertEquals(HttpStatusCode.OK, sent.status)
                    text = Json.parseToJsonElement(sent.bodyAsText()).jsonObject.getValue("text").jsonPrimitive.content
                    assertTrue(text.contains("mail msg-busy"))
                    // The main chat got its ticket. Neither its callback nor Desktop's audit reached Splice.
                }
            }
            testApplication {
                val reopened = PeerMailbox(fx.store, fx.peer.stateDir, LogSink {})
                fx.delivery(reopened).use { restarted ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = restarted.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"after","timeout_ms":750}""")
                    }
                    restarted.startRecovery()
                    assertEquals(HttpStatusCode.NoContent, request().status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, fx.input(text) + start + "\n")
                    val next = Json.parseToJsonElement(request().bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `a live poll after restart cannot take a message the main chat already claimed`() =
        UserHome.within(tempDir.resolve("thread-live")) {
            testApplication {
                val fx = threadFixture()
                val rig = fx.delivery().use { first ->
                    val opened = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = first.threads)
                    routing { opened.routes.register(this) }
                    first.startRecovery()
                    val ticket = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${opened.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"old","timeout_ms":5000}""")
                    }
                    assertEquals(HttpStatusCode.OK, ticket.status)
                    opened
                }
                val peer = fx.peer
                val active = DesktopPeerDirectDelivery({ rig.steer }, { peer.mailbox }, LogSink {}, store = fx.store)
                active.use {
                    coroutineScope {
                        val poll = async { rig.steer.takeNext(peer.cliId, 5_000L) }
                        rig.steer.awaitWaiting(peer.cliId, poll)
                        val status = CompletableDeferred<DeliveryStatus>()
                        active.deliver(peer.dpPeer, "msg-busy", "eli", "Please review PR #42") { state, _ ->
                            status.complete(state)
                            ReceiptOutcome.SENT
                        }
                        assertEquals(DeliveryStatus.HELD, withTimeout(5_000L) { status.await() })
                        rig.steer.markIdle(peer.cliId)
                        assertEquals(null, poll.await())
                        assertEquals(0L, peer.mailbox.readCursor(peer.dpPeer))
                    }
                }
            }
        }

    @Test
    fun `a mail id reused after both journal files roll gets its own thread handoff`() =
        UserHome.within(tempDir.resolve("thread-roll")) {
            testApplication {
                val fx = threadFixture()
                val original = Files.readAllLines(fx.journal).first()
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun dispatch() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"same","timeout_ms":750}""")
                    }.let { reply ->
                        assertEquals(HttpStatusCode.OK, reply.status)
                        Json.parseToJsonElement(reply.bodyAsText()).jsonObject
                    }

                    val queued = CompletableDeferred<Unit>()
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    delivery.deliver(fx.peer.dpPeer, "msg-idle", "eli", "Wake up") { _, _ ->
                        queued.complete(Unit)
                        ReceiptOutcome.SENT
                    }
                    withTimeout(5_000L) { queued.await() }
                    val old = dispatch()
                    // Neither journal file retains the original message, but the main never returned its ticket.
                    Files.writeString(fx.journal, original.replace(""""seq":1""", """"seq":101""") + "\n")
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    val fresh = dispatch()
                    assertEquals(old["text"], fresh["text"])
                    assertTrue(old.getValue("id") != fresh.getValue("id"))
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }

    @Test
    fun `a late inbox acknowledgement leaves the newer thread ticket under the same id in place`() =
        UserHome.within(tempDir.resolve("thread-late-ack")) {
            testApplication {
                val fx = threadFixture()
                val peer = fx.peer.dpPeer
                val mailbox = fx.peer.mailbox
                // The inbox moved its cursor but the daemon has not yet returned that acknowledgement.
                val old = mailbox.ack(peer, 1L)
                val first = Files.readAllLines(fx.journal).first()
                Files.writeString(fx.journal, first.replace(""""seq":1""", """"seq":101""") + "\n")
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request(turn: String, extra: String = "") = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"$turn","timeout_ms":1000$extra}""")
                    }
                    suspend fun claim(turn: String) = request(turn).let { reply ->
                        assertEquals(HttpStatusCode.OK, reply.status)
                        Json.parseToJsonElement(reply.bodyAsText()).jsonObject
                    }

                    delivery.deliver(peer, "msg-busy", "eli", "Please review PR #42", null)
                    val newer = claim("now")
                    delivery.acknowledge(peer, old.after, old.through)

                    // Only a still-live ticket can accept this refusal and offer the mail on the next turn.
                    val refused = request("now", ""","id":${newer.getValue("id")},"refused":true""")
                    assertEquals(HttpStatusCode.NoContent, refused.status)
                    val next = claim("next")
                    assertEquals(newer.getValue("text"), next.getValue("text"))
                    assertTrue(newer.getValue("id") != next.getValue("id"))
                    assertEquals(1L, mailbox.readCursor(peer))
                    assertEquals(1L, mailbox.counts(peer).unread)
                }
            }
        }

    @Test
    fun `a late thread start cannot read or confirm a new send under the same id`() =
        UserHome.within(tempDir.resolve("thread-late")) {
            testApplication {
                val fx = threadFixture()
                val dir = Files.createDirectories(fx.peer.stateDir.resolve("peers/eli"))
                val registration = fx.store.register(
                    PeerRequest("eli", dir.toString(), listOf("*")),
                    emptySet(),
                ) as PeerRegistration.Registered
                val key = Files.readString(registration.keyFile).trim()
                val principal = checkNotNull(fx.store.principal("Bearer $key"))
                val sessions = SessionRegistry(dir, RouteOfPid { SessionRoute.Unknown })
                val services = PeerServiceSource { PeerServices(mail = fx.peer.mailbox) }
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    val parts = PeerParts(fx.store, sessions, null, services, LogSink {}, desktopDelivery = delivery)
                    val self = PeerSelfRoutes(parts)
                    routing {
                        rig.routes.register(this)
                        get("/api/peers/self/sent/{msgId}") { self.sent(call, principal) }
                    }
                    delivery.deliver(fx.peer.dpPeer, "msg-busy", "eli", "Please review PR #42", null)
                    val dispatch = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"sent","timeout_ms":1000}""")
                    }
                    assertEquals(HttpStatusCode.OK, dispatch.status)
                    val payload = Json.parseToJsonElement(dispatch.bodyAsText()).jsonObject
                    val text = payload.getValue("text").jsonPrimitive.content
                    val at = Instant.parse("2026-12-20T01:02:00Z").toEpochMilli()
                    val replacement = Files.readAllLines(fx.journal).first()
                        .replace(""""seq":1""", """"seq":101""").replace(""""at":1""", """"at":$at""")
                    Files.writeString(fx.journal, "$replacement\n")
                    val target = """{"name":"${fx.peer.dpPeer}"}"""
                    val sent = """{"at":$at,"id":"msg-busy","to":$target,"bytes":20,"outcome":"submitted"}"""
                    Files.writeString(dir.resolve("outbox.jsonl"), "$sent\n")

                    fun start(uuid: String, time: String): String {
                        val row = """{"type":"command_lifecycle","command_uuid":"$uuid","state":"started",""" +
                            """"timestamp":"$time"}"""
                        return fx.input(text, uuid = uuid, time = time) + row + "\n"
                    }
                    val old = start("old", "2026-12-20T01:01:01Z")
                    Files.writeString(fx.audit, old)
                    withTimeout(5_000L) { while (fx.peer.mailbox.readCursor(fx.peer.dpPeer) == 0L) yield() }
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val path = "/api/peers/self/sent/msg-busy"
                    suspend fun status() = Json.parseToJsonElement(client.get(path).bodyAsText()).jsonObject
                    assertEquals("accepted", status().getValue("status").jsonPrimitive.content)
                    Files.writeString(fx.audit, old + start("new", "2026-12-20T01:02:01Z"))
                    val current = status()
                    assertEquals("delivered", current.getValue("status").jsonPrimitive.content)
                    val receipt = current.getValue("receipt").jsonObject
                    assertEquals((at + 1_000).toString(), receipt.getValue("at").jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `restart after a native enqueue waits for that command and then releases the next mail`() =
        UserHome.within(tempDir.resolve("thread-enqueued")) {
            testApplication {
                val fx = threadFixture()
                val first = "Message from the session eli (mail msg-busy):\n\nPlease review PR #42"
                val queued = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"queued"}"""
                Files.writeString(fx.audit, fx.input(first) + queued + "\n")
                fx.delivery().use { delivery ->
                    val rig = steerRig(fx.peer.stateDir, null, fx.peer.xdg, threads = delivery.threads)
                    routing { rig.routes.register(this) }
                    suspend fun request() = client.post("/hooks/steer/thread") {
                        header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"session":"${fx.mainCli}","turn":"new-run","timeout_ms":750}""")
                    }
                    delivery.startRecovery()
                    assertEquals(HttpStatusCode.NoContent, request().status)
                    assertEquals(0L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                    val start = """{"type":"command_lifecycle","command_uuid":"in-thread","state":"started"}"""
                    Files.writeString(fx.audit, start + "\n", java.nio.file.StandardOpenOption.APPEND)
                    val next = Json.parseToJsonElement(request().bodyAsText()).jsonObject
                    assertTrue(next.getValue("text").jsonPrimitive.content.contains("mail msg-idle"))
                    assertEquals(1L, fx.peer.mailbox.readCursor(fx.peer.dpPeer))
                }
            }
        }
}
