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
import io.ktor.server.routing.post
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
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.peer.PeersMount
import splice.app.control.peerGuardFor
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.Utf8Digest
import splice.desktop.steer.DeliveredSteer
import splice.desktop.steer.DesktopDeliveryTiming
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.RecoveredReceiptFactory
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.desktop.steer.SteerDelivery
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.DesktopProjectDelivery
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ReceiptOutcome
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class DesktopPeerDirectDeliveryTest {
    @TempDir
    lateinit var tempDir: Path

    private val fastTiming = DesktopDeliveryTiming(
        receiptWaitMs = 40L,
        steerStatusPollMs = 40L,
        unknownAuditWaitMs = 120L,
        unknownAuditStepMs = 30L,
    )

    @Test
    fun `ended Project stays unread across restart and explicit inbox ack settles only its page`() = testApplication {
        val fx = peerFixture("ended")
        val sender = "worker-1"
        val address = "uds:/tmp/sender.sock"
        fx.writeJournal(1L, "first", "Worker #1", "Same words", address, sender)
        fx.writeJournal(2L, "second", "Worker #1", "Same words", address, sender)
        val receipts = CopyOnWriteArrayList<Triple<String, DeliveryStatus, String?>>()
        fun receipt(id: String) = DesktopPeerReceipt { status, detail ->
            receipts += Triple(id, status, detail)
            ReceiptOutcome.SENT
        }
        val first = DesktopPeerDirectDelivery(steer = { null }, mail = { fx.mailbox }, log = LogSink {})
        first.use {
            first.deliver(fx.dpPeer, "first", sender, "Same words", receipt("first"))
            withTimeout(5_000L) { while (receipts.isEmpty()) yield() }
            assertEquals(DeliveryStatus.HELD, receipts.single().second)
            assertTrue(receipts.single().third.orEmpty().contains("next turn"))
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
        }
        receipts.clear()
        val steer = desktopSteer(fx, AtomicLong(10_000L))
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            receiptFor = RecoveredReceiptFactory { _, id, _, _ -> receipt(id) },
            timing = fastTiming,
        )
        val key = Files.readString(fx.store.keyFile(fx.dpPeer)).trim()
        val principal = checkNotNull(fx.store.principal("Bearer $key"))
        val sessions = SessionRegistry(fx.root, RouteOfPid { SessionRoute.Unknown })
        val services = PeerServiceSource { PeerServices(mail = fx.mailbox) }
        val parts = PeerParts(fx.store, sessions, null, services, LogSink {}, desktopDelivery = delivery)
        val self = PeerSelfRoutes(parts)
        application {
            routing {
                get("/inbox") { self.inbox(call, principal) }
                post("/ack") { self.ack(call, principal) }
            }
        }
        suspend fun unread() = client.get("/inbox?kinds=message&unread=true").bodyAsText()
        suspend fun ack(seq: Long) = client.post("/ack") {
            contentType(ContentType.Application.Json)
            setBody("""{"through":$seq}""")
        }
        delivery.use {
            delivery.startRecovery()
            withTimeout(5_000L) { while (receipts.size < 2) yield() }
            val page = unread()
            assertTrue("first" in page, page)
            assertTrue(page.indexOf("first") < page.indexOf("second"), page)
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
            assertTrue(receipts.all { it.second == DeliveryStatus.HELD && "next turn" in it.third.orEmpty() })
            assertEquals(HttpStatusCode.OK, ack(1).status)
            val remaining = unread()
            assertTrue("second" in remaining, remaining)
            assertTrue("first" !in remaining, remaining)
            assertEquals(HttpStatusCode.OK, ack(1).status)
            assertEquals(HttpStatusCode.OK, ack(2).status)
            assertEquals(0L, fx.mailbox.counts(fx.dpPeer).unread)
            val delivered = receipts.filter { it.second == DeliveryStatus.DELIVERED }
            assertEquals(listOf("first", "second"), delivered.map { it.first })
        }
    }

    @Test
    fun `a live listener receives older unread mail before the new send in journal order`() = testApplication {
        val fx = peerFixture("ordered")
        fx.writeJournal(1L, "older", "worker", "older")
        fx.writeJournal(2L, "newer", "worker", "newer")
        val steer = desktopSteer(fx, AtomicLong(10_000L))
        val delivered = CompletableDeferred<DeliveryStatus>()
        val delivery = DesktopPeerDirectDelivery(steer = { steer }, mail = { fx.mailbox }, log = LogSink {})
        delivery.use {
            coroutineScope {
                val first = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, first)
                val receipt = DesktopPeerReceipt { status, _ ->
                    delivered.complete(status)
                    ReceiptOutcome.SENT
                }
                delivery.deliver(fx.dpPeer, "newer", "worker", "newer", receipt)
                val older = requireNotNull(first.await())
                assertEquals("Message from the session worker (mail older):\n\nolder", older.text)
                assertEquals(false, older.asUser)
                assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
                val second = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, second)
                steer.recordReceipt(older.id, SteerDelivery.ENTERED)
                val newer = requireNotNull(second.await())
                assertEquals("Message from the session worker (mail newer):\n\nnewer", newer.text)
                assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
                steer.recordReceipt(newer.id, SteerDelivery.ENTERED)
                assertEquals(DeliveryStatus.DELIVERED, withTimeout(5_000L) { delivered.await() })
                withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) != 2L) yield() }
            }
            assertEquals(0L, fx.mailbox.counts(fx.dpPeer).unread)
        }
    }

    @Test
    fun `archived chat reports dropped and stops retrying`() = testApplication {
        val fx = peerFixture("archived")
        fx.writeJournal(1L, "msg-arch", "eli", "Chat archived")
        val archivedJson = """{"sessionId":"local_12345678-0000-0000-0000-000000000000",""" +
            """"spaceId":"space-archived","isArchived":true}"""
        Files.writeString(fx.chatFile, archivedJson)
        val receipts = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            delivery.deliver(
                fx.dpPeer,
                "msg-arch",
                "eli",
                "Chat archived",
                DesktopPeerReceipt { status, detail ->
                    receipts += status to detail
                    ReceiptOutcome.SENT
                },
            )
            // The terminal receipt goes first; the cursor is the last durable step.
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L) yield() }
            assertEquals(DeliveryStatus.DROPPED, receipts.single().first)
            assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `a lost handoff and the next message stay unread for the next turn`() = testApplication {
        val fx = peerFixture("dead-handed")
        fx.writeJournal(1L, "msg-dead-1", "eli", "First before crash")
        fx.writeJournal(2L, "msg-dead-2", "eli", "Second after crash")
        val nowMs = AtomicLong(10_000L)
        val steer = desktopSteer(fx, nowMs)
        val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
        val onReceipt: (String) -> DesktopPeerReceipt = { id ->
            DesktopPeerReceipt { status, _ ->
                receipts += id to status
                ReceiptOutcome.SENT
            }
        }
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            val handed = coroutineScope {
                val poll = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, poll)
                delivery.deliver(fx.dpPeer, "msg-dead-1", "eli", "First before crash", onReceipt("msg-dead-1"))
                delivery.deliver(fx.dpPeer, "msg-dead-2", "eli", "Second after crash", onReceipt("msg-dead-2"))
                withTimeout(5_000L) { poll.await() }
            }
            assertTrue(handed != null, "msg-dead-1 should be handed to the live mod")

            // Mod dies without posting a receipt or polling again; advance clock past poll-silence threshold.
            nowMs.addAndGet(60_000L)
            withTimeout(5_000L) { while (receipts.size < 2) yield() }
            assertEquals(
                listOf("msg-dead-1" to DeliveryStatus.HELD, "msg-dead-2" to DeliveryStatus.HELD),
                receipts.toList(),
            )
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `restart before entered keeps peer ID and orders identical mail behind the receipt`() = testApplication {
        val fx = peerFixture("dup-restart")
        val sender = "worker-1"
        val address = "uds:/tmp/sender.sock"
        fx.writeJournal(1L, "msg-dup", "Worker #1 (busy)", "Same words", address, sender)
        fx.writeJournal(2L, "msg-next", "Worker #1 (busy)", "Same words", address, sender)
        fx.writeJournal(3L, "msg-last", "Worker #1 (busy)", "Follow up", address, sender)
        val nowMs = AtomicLong(10_000L)
        val steerBefore = desktopSteer(fx, nowMs)
        val oldId = "peer-" + Utf8Digest().of("${fx.dpPeer}\u0000msg-dup").take(32)
        coroutineScope {
            val poll = async { steerBefore.takeNext(fx.cliId, timeoutMs = 5_000L) }
            steerBefore.awaitWaiting(fx.cliId, poll)
            // The original daemon handed off the untagged envelope, not the display title.
            steerBefore.submitPeer(fx.dpPeer, oldId, "Message from the session $sender:\n\nSame words")
            assertEquals(oldId, withTimeout(5_000L) { poll.await() }?.id)
        }

        val queued = buildJsonObject {
            put("type", "user")
            put("uuid", "queued-id")
            put("isReplay", true)
            put(
                "plugin_prompt",
                buildJsonObject {
                    put("name", "splice-steer")
                    put("text", "Message from the session $sender:\n\nSame words")
                },
            )
            put("message", buildJsonObject { put("content", "The splice-steer plugin sent queued mail") })
        }
        Files.writeString(fx.auditFile, "$queued\n" + lifecycle("other"))
        val steerAfter = desktopSteer(fx, nowMs)
        val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
        val helperReady = AtomicBoolean(true)
        val waitingForHelper = CompletableDeferred<Unit>()
        val delivery = DesktopPeerDirectDelivery(
            steer = { steerAfter },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            receiptFor = RecoveredReceiptFactory { _, id, _, _ ->
                if (helperReady.get()) {
                    DesktopPeerReceipt { status, _ ->
                        receipts += id to status
                        ReceiptOutcome.SENT
                    }
                } else {
                    waitingForHelper.complete(Unit)
                    null
                }
            },
            timing = fastTiming,
        )
        try {
            delivery.startRecovery()
            steerAfter.recordReceipt(oldId, SteerDelivery.UNKNOWN)
            withTimeout(5_000L) { while (receipts.isEmpty()) yield() }
            assertEquals("msg-dup" to DeliveryStatus.HELD, receipts.single())
            helperReady.set(false)
            steerAfter.recordReceipt(oldId, SteerDelivery.ENTERED)
            withTimeout(5_000L) { waitingForHelper.await() }
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
            helperReady.set(true)
            withTimeout(5_000L) { while (receipts.size < 4) yield() }
            assertEquals(
                listOf(
                    "msg-dup" to DeliveryStatus.HELD,
                    "msg-dup" to DeliveryStatus.DELIVERED,
                    "msg-next" to DeliveryStatus.HELD,
                    "msg-last" to DeliveryStatus.HELD,
                ),
                receipts.toList(),
            )
            assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `status reconciles an old held receipt only with an ID and sender bound wake`() = testApplication {
        val fx = peerFixture("held-status")
        val sender = "worker-5"
        val registration = fx.store.register(
            PeerRequest(sender, fx.root.toString(), listOf("*")),
            emptySet(),
        ) as PeerRegistration.Registered
        val key = Files.readString(registration.keyFile).trim()
        val principal = checkNotNull(fx.store.principal("Bearer $key"))
        fx.writeJournal(1L, "wake-1", "Worker #5", "hello", senderId = sender)
        val dir = Files.createDirectories(fx.stateDir.resolve("peers/$sender"))
        val target = """{"name":"${fx.dpPeer}"}"""
        val sent = """{"at":1,"id":"wake-1","to":$target,"bytes":5,"outcome":"submitted"}"""
        val held = """{"seq":1,"kind":"receipt","origMsgId":"wake-1","at":2,"status":"held","detail":"screen locked"}"""
        Files.writeString(dir.resolve("outbox.jsonl"), "$sent\n")
        Files.writeString(dir.resolve("journal.jsonl"), "$held\n")
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
        )
        val sessions = SessionRegistry(dir, RouteOfPid { SessionRoute.Unknown })
        val services = PeerServiceSource { PeerServices(mail = fx.mailbox) }
        val parts = PeerParts(fx.store, sessions, null, services, LogSink {}, desktopDelivery = delivery)
        val self = PeerSelfRoutes(parts)
        application { routing { get("/api/peers/self/sent/{msgId}") { self.sent(call, principal) } } }
        val path = "/api/peers/self/sent/wake-1"
        val state = Files.createDirectories(fx.xdg.resolve("claude-splice/Claude-3p/splice-wake"))
        val local = fx.chatFile.fileName.toString().removeSuffix(".json")
        val wake = state.resolve(Utf8Digest().of("$local:wake-1"))
        try {
            Files.writeString(wake, """{"hash":"unrelated","uuid":"u1","status":"delivered"}""")
            assertTrue("screen locked" in client.get(path).bodyAsText())
            val hash = Utf8Digest().of("Message from the session Worker #5:\n\nhello")
            Files.writeString(wake, """{"hash":"$hash","uuid":"u1","status":"submitted"}""")
            assertTrue("screen locked" in client.get(path).bodyAsText())
            val started = """{"type":"command_lifecycle","state":"started","command_uuid":"u1",""" +
                """"timestamp":"2026-01-01T12:34:56Z"}"""
            Files.writeString(fx.auditFile, "$started\n")
            assertTrue("delivered" in client.get(path).bodyAsText())
            Files.writeString(wake, """{"hash":"$hash","uuid":"u1","status":"delivered"}""")
            val final = client.get(path).bodyAsText()
            assertTrue("delivered" in final && "screen locked" !in final, final)
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `a writer that asks as its receipt arrives reads delivered for a message that entered the turn`() =
        statusAsTheReceiptArrives("entered") { _, steer, handed ->
            steer.recordReceipt(handed.id, SteerDelivery.ENTERED)
        }

    @Test
    fun `a writer that asks as its receipt arrives reads delivered for a command only the audit saw start`() =
        statusAsTheReceiptArrives("audited") { fx, _, handed ->
            val command = buildJsonObject {
                put("type", "queued_command")
                put("source_uuid", "u1")
                put("origin", buildJsonObject { put("kind", "plugin"); put("name", "splice-steer") })
                put("prompt", handed.text)
            }
            val started = """{"type":"command_lifecycle","state":"started","command_uuid":"u1",""" +
                """"timestamp":"2026-01-01T12:34:56Z"}"""
            Files.writeString(fx.auditFile, """{"type":"attachment","attachment":$command}""" + "\n$started\n")
        }

    /** The writer asks for the status of its send while its `delivered` receipt is being handled, which is before the
     *  chat's read cursor moves. [start] is how the message's command is seen to start. */
    private fun statusAsTheReceiptArrives(
        tag: String,
        start: (DesktopMailFixture, DesktopSteer, DeliveredSteer) -> Unit,
    ) = testApplication {
        val fx = peerFixture(tag)
        val sender = "worker-5"
        val registered = fx.store.register(PeerRequest(sender, fx.root.toString(), listOf("*")), emptySet())
        val key = Files.readString((registered as PeerRegistration.Registered).keyFile).trim()
        val principal = checkNotNull(fx.store.principal("Bearer $key"))
        fx.writeJournal(1L, "wake-1", "Worker #5", "hello", senderId = sender)
        val dir = Files.createDirectories(fx.stateDir.resolve("peers/$sender"))
        val target = """{"name":"${fx.dpPeer}"}"""
        val sent = """{"at":1,"id":"wake-1","to":$target,"bytes":5,"outcome":"submitted"}"""
        Files.writeString(dir.resolve("outbox.jsonl"), "$sent\n")
        val steer = desktopSteer(fx, AtomicLong(10_000L))
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        val sessions = SessionRegistry(dir, RouteOfPid { SessionRoute.Unknown })
        val services = PeerServiceSource { PeerServices(mail = fx.mailbox) }
        val self = PeerSelfRoutes(
            PeerParts(fx.store, sessions, null, services, LogSink {}, desktopDelivery = delivery),
        )
        application { routing { get("/api/peers/self/sent/{msgId}") { self.sent(call, principal) } } }
        val asked = CompletableDeferred<Pair<Long, String>>()
        val receipt = DesktopPeerReceipt { status, _ ->
            if (status == DeliveryStatus.DELIVERED) {
                val row = """{"seq":1,"kind":"receipt","origMsgId":"wake-1","at":2,"status":"delivered"}"""
                Files.writeString(dir.resolve("journal.jsonl"), "$row\n")
                val answer = client.get("/api/peers/self/sent/wake-1").bodyAsText()
                asked.complete(fx.mailbox.readCursor(fx.dpPeer) to answer)
            }
            ReceiptOutcome.SENT
        }
        delivery.use {
            val handed = coroutineScope {
                val poll = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, poll)
                delivery.deliver(fx.dpPeer, "wake-1", sender, "hello", receipt)
                withTimeout(5_000L) { checkNotNull(poll.await()) }
            }
            start(fx, steer, handed)

            val (cursor, answer) = withTimeout(5_000L) { asked.await() }
            assertEquals(0L, cursor, "the receipt goes before the cursor moves")
            val status = JsonScalars.str(Json.parseToJsonElement(answer).jsonObject, "status")
            assertEquals("delivered", status, answer)
            // The cursor moves after the receipt, and close does not wait for it: a test that ended between the two
            // would have its folder deleted while the cursor is written.
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L) yield() }
        }
    }

    private fun lifecycle(id: String, state: String = "started") =
        """{"type":"command_lifecycle","command_uuid":"$id","state":"$state"}""" + "\n"

    @Test
    fun `unknown steer needs a matching start otherwise stays unread`() = testApplication {
        val fx = peerFixture("unknown-once")
        fx.writeJournal(1L, "msg-unk-audit", "eli", "Landed before stop")
        fx.writeJournal(2L, "msg-unk-wake", "eli", "Lost on stop")
        val steer = desktopSteer(fx, AtomicLong(10_000L))
        val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
        val onReceipt: (String) -> DesktopPeerReceipt = { id ->
            DesktopPeerReceipt { status, _ ->
                receipts += id to status
                ReceiptOutcome.SENT
            }
        }
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            // Case A: UNKNOWN receipt, but message lands in audit.jsonl -> delivered without wake.
            val handed1 = coroutineScope {
                val poll1 = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, poll1)
                delivery.deliver(fx.dpPeer, "msg-unk-audit", "eli", "Landed before stop", onReceipt("msg-unk-audit"))
                withTimeout(5_000L) { checkNotNull(poll1.await()) }
            }
            val attachment = buildJsonObject {
                put("type", "queued_command")
                put("source_uuid", "u1")
                put("origin", buildJsonObject { put("kind", "plugin"); put("name", "splice-steer") })
                put("prompt", handed1.text)
            }
            // A new chat's first transcript appears only after the message was handed to it.
            val project = Files.createDirectories(fx.auditFile.parent.resolve(".claude/projects/fixture"))
            val transcript = project.resolve("${fx.cliId}.jsonl")
            Files.writeString(transcript, """{"type":"attachment","uuid":"other","attachment":$attachment}""" + "\n")
            Files.writeString(fx.auditFile, lifecycle("other"))
            steer.recordReceipt(handed1.id, SteerDelivery.UNKNOWN)
            withTimeout(5_000L) { while (receipts.isEmpty()) yield() }
            assertEquals("msg-unk-audit" to DeliveryStatus.HELD, receipts.single())
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))
            Files.writeString(fx.auditFile, lifecycle("u1"), java.nio.file.StandardOpenOption.APPEND)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L) yield() }

            // Case B: a replay without a matching start is not proof.
            val handed2 = coroutineScope {
                val poll2 = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                steer.awaitWaiting(fx.cliId, poll2)
                delivery.deliver(fx.dpPeer, "msg-unk-wake", "eli", "Lost on stop", onReceipt("msg-unk-wake"))
                withTimeout(5_000L) { checkNotNull(poll2.await()) }
            }
            val replay = buildJsonObject {
                put("type", "user")
                put("uuid", "u2")
                put("isReplay", true)
                put("message", buildJsonObject { put("content", handed2.text) })
            }
            Files.writeString(fx.auditFile, "$replay\n", java.nio.file.StandardOpenOption.APPEND)
            steer.recordReceipt(handed2.id, SteerDelivery.UNKNOWN)
            withTimeout(5_000L) { while (receipts.size < 3) yield() }
            assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
            assertEquals(
                listOf(
                    "msg-unk-audit" to DeliveryStatus.HELD,
                    "msg-unk-audit" to DeliveryStatus.DELIVERED,
                    "msg-unk-wake" to DeliveryStatus.HELD,
                ),
                receipts.toList(),
            )
        } finally {
            delivery.close()
        }
    }

    private fun desktopSteer(fx: DesktopMailFixture, nowMs: AtomicLong): DesktopSteer {
        val paths = SignedSteerPaths(fx.stateDir, fx.xdg)
        return DesktopSteer(
            fx.stateDir.resolve("desktop-steer.json"),
            SignedSteerVerifier(paths.keyPaths()),
            paths = paths,
            clock = { nowMs.get() },
            waitForModMs = 0L,
        )
    }

    private suspend fun peerFixture(tag: String): DesktopMailFixture {
        val root = tempDir.resolve("fx-$tag")
        val xdg = root.resolve("xdg")
        val acctDir = Files.createDirectories(
            xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/01234567/89abcdef"),
        )
        val spaceId = "space-$tag"
        Files.writeString(acctDir.resolve("spaces.json"), """{"spaces":[{"id":"$spaceId","name":"Work"}]}""")
        val shortId = "12345678"
        val localId = "local_$shortId-0000-0000-0000-000000000000"
        val cliId = UUID.randomUUID().toString()
        val chatFile = acctDir.resolve("$localId.json")
        val chatDir = Files.createDirectories(acctDir.resolve(shortId))
        val hostCwd = Files.createDirectories(chatDir.resolve("host-cwd"))
        val auditFile = chatDir.resolve("audit.jsonl")
        Files.writeString(
            chatFile,
            """{"sessionId":"$localId","cliSessionId":"$cliId","spaceId":"$spaceId",""" +
                """"hostLoopMode":true,"isArchived":false}""",
        )
        val suffix = UUID.nameUUIDFromBytes("$chatFile:\"$spaceId\"".toByteArray())
            .toString().replace("-", "").take(28)
        val dpPeer = "dp-$suffix"
        val store = PeerStore(root.resolve("settings"))
        store.register(PeerRequest(name = dpPeer, cwd = hostCwd.toString(), sendTo = listOf("*")), emptySet())
        val stateDir = root.resolve("state")
        Files.createDirectories(stateDir.resolve("peers/$dpPeer"))
        val mailbox = PeerMailbox(store, stateDir, LogSink {})
        return DesktopMailFixture(dpPeer, cliId, root, store, mailbox, auditFile, chatFile)
    }
}

class DesktopProjectDiscoveryTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `sending to an unregistered dp- chat registers only that chat on demand and delivers in one step`() =
        testApplication {
            val root = tempDir.resolve("fx-ondemand")
            val xdg = root.resolve("xdg")
            val acctDir = Files.createDirectories(
                xdg.resolve("claude-splice/Claude-3p/local-agent-mode-sessions/01234567/89abcdef"),
            )
            val spacesJson = """{"spaces":[{"id":"sp-live","name":"Torad Code"},""" +
                """{"id":"sp-arch","name":"Old","archivedAt":1700000000}]}"""
            Files.writeString(acctDir.resolve("spaces.json"), spacesJson)
            fun writeChat(shortId: String, spaceId: String, title: String, archived: Boolean): String {
                val localId = "local_$shortId-0000-0000-0000-000000000000"
                val file = acctDir.resolve("$localId.json")
                Files.createDirectories(acctDir.resolve("$shortId/host-cwd"))
                Files.writeString(
                    file,
                    """{"sessionId":"$localId","spaceId":"$spaceId","title":"$title",""" +
                        """"hostLoopMode":true,"isArchived":$archived}""",
                )
                val suffix = UUID.nameUUIDFromBytes("$file:\"$spaceId\"".toByteArray())
                    .toString().replace("-", "").take(28)
                return "dp-$suffix"
            }

            val targetPeer = writeChat("11111111", "sp-live", "Projects thread", archived = false)
            val untouchedPeer = writeChat("44444444", "sp-live", "Other chat", archived = false)
            val archivedPeer = writeChat("22222222", "sp-live", "Done thread", archived = true)
            val store = PeerStore(root.resolve("settings"))
            val senderReg = store.register(
                PeerRequest(
                    name = "eli",
                    cwd = root.toString(),
                    sendTo = listOf("*"),
                    label = PeerLabel(displayName = targetPeer),
                ),
                emptySet(),
            ) as PeerRegistration.Registered
            val senderKey = Files.readString(senderReg.keyFile).trim()
            val sessionsDir = Files.createDirectories(root.resolve("sessions"))
            val helperSockets = java.util.concurrent.ConcurrentHashMap<String, String>()
            helperSockets["eli"] = root.resolve("eli.sock").toString()
            val helpers = onDemandHelpers(store, sessionsDir, helperSockets)
            val delivered = CopyOnWriteArrayList<Pair<String, String>>()
            val mount = onDemandPeersMount(root, store, helpers, delivered)
            application { routing { mount.register(this) } }

            assertEquals(1, store.list().size, "nothing registered at startup beyond sender")
            val send = client.post("/api/peers/self/send") {
                header(HttpHeaders.Authorization, "Bearer $senderKey")
                contentType(ContentType.Application.Json)
                setBody("""{"to":"$targetPeer","text":"Hello ended chat"}""")
            }
            assertEquals(HttpStatusCode.Accepted, send.status, send.bodyAsText())
            assertEquals(2, store.list().size, "peer list must grow by exactly one")
            assertTrue(store.get(targetPeer) != null)
            assertEquals(null, store.get(untouchedPeer), "unmessaged chat must stay unregistered")
            assertEquals(listOf(targetPeer to "Hello ended chat"), delivered.toList())

            val archSend = client.post("/api/peers/self/send") {
                header(HttpHeaders.Authorization, "Bearer $senderKey")
                contentType(ContentType.Application.Json)
                setBody("""{"to":"$archivedPeer","text":"Should fail"}""")
            }
            assertEquals(HttpStatusCode.NotFound, archSend.status, archSend.bodyAsText())
            assertEquals(null, store.get(archivedPeer), "archived chat must not be registered")
        }

    private fun onDemandHelpers(
        store: PeerStore,
        sessionsDir: Path,
        sockets: java.util.concurrent.ConcurrentHashMap<String, String>,
    ): PeerHelpers = object : PeerHelpers {
        override suspend fun start(name: String): Long {
            val peer = checkNotNull(store.get(name))
            val pid = ProcessHandle.current().pid()
            val sock = sessionsDir.resolve("$name.sock").toString()
            sockets[name] = sock
            val row = """{"pid":$pid,"sessionId":"${peer.sessionId}","cwd":"${peer.cwd}",""" +
                """"kind":"splice-peer","name":"$name","peerProtocol":1,"messagingSocketPath":"$sock"}"""
            Files.writeString(sessionsDir.resolve("$pid.json"), row)
            return pid
        }

        override suspend fun stop(name: String) = Unit

        override fun reload(name: String) = Unit

        override fun running(name: String): RunningHelper? =
            sockets[name]?.let { RunningHelper(ProcessHandle.current().pid(), it) }
    }

    private fun onDemandPeersMount(
        root: Path,
        store: PeerStore,
        helpers: PeerHelpers,
        delivered: CopyOnWriteArrayList<Pair<String, String>>,
    ): PeersMount {
        val xdg = root.resolve("xdg")
        val sessionsDir = root.resolve("sessions")
        val log = LogSink {}
        val outbox = object : PeerOutbox {
            override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?) =
                SendOutcome.Submitted(msgId ?: "m-1")

            override suspend fun receipt(
                toAddress: String,
                origMsgId: String,
                status: DeliveryStatus,
                detail: String?,
                sender: PeerSender,
            ): Boolean = true
        }
        val services = PeerServices(helpers, PeerMailbox(store, root.resolve("state"), log))
        val registry = SessionRegistry(sessionsDir, RouteOfPid { SessionRoute.Unknown })
        val delivery = DesktopProjectDelivery { peer, _, _, text, _ -> delivered += peer to text }
        val parts = PeerParts(store, registry, outbox, PeerServiceSource { services }, log, desktopDelivery = delivery)
        val key = MgmtKey(StatePaths(baseOverride = root.resolve("control")))
        val guard = peerGuardFor(key, log, store)
        val discovery = DesktopProjectChatDiscovery(
            EnvReader { k -> if (k == "XDG_CONFIG_HOME") xdg.toString() else null },
            log,
        )
        return PeersMount(parts, guard, desktopDiscovery = discovery)
    }

    @Test
    fun `legacy owned dp peer migrates to ownerless on same cwd and refuses different cwd`() = testApplication {
        val root = tempDir.resolve("fx-dp-migrate")
        val cwd = Files.createDirectories(root.resolve("host-cwd")).toString()
        val otherCwd = Files.createDirectories(root.resolve("other-cwd")).toString()
        val store = PeerStore(root.resolve("settings"))
        val processes = PeerOwnerProcesses()
        val me = checkNotNull(processes.capture(ProcessHandle.current().pid()))
        val dp = "dp-203e2e15a50a311eab3d37f41735"

        val first = store.register(PeerRequest(dp, cwd, listOf("*"), me), emptySet())
        assertTrue(first is PeerRegistration.Registered, "initial owned registration succeeds: $first")
        val key = Files.readString((first as PeerRegistration.Registered).keyFile)

        val wrongCwd = store.register(PeerRequest(dp, otherCwd, listOf("*")), emptySet())
        assertTrue(wrongCwd is PeerRegistration.Refused, "different cwd must stay refused: $wrongCwd")

        val migrated = store.register(PeerRequest(dp, cwd, listOf("*")), emptySet())
        assertTrue(migrated is PeerRegistration.Registered, "same cwd migrates to ownerless: $migrated")
        assertEquals(key, Files.readString((migrated as PeerRegistration.Registered).keyFile))
        assertEquals(null, store.nativeOwners[dp])
    }
}

private data class DesktopMailFixture(
    val dpPeer: String,
    val cliId: String,
    val root: Path,
    val store: PeerStore,
    val mailbox: PeerMailbox,
    val auditFile: Path,
    val chatFile: Path,
) {
    val stateDir: Path = root.resolve("state")
    val xdg: Path = root.resolve("xdg")
    private val journalFile: Path = stateDir.resolve("peers/$dpPeer/journal.jsonl")
    fun writeJournal(
        seq: Long,
        id: String,
        fromName: String,
        text: String,
        senderAddress: String? = null,
        senderId: String? = null,
    ) {
        val row = buildJsonObject {
            put("seq", seq)
            put("at", 1_000L + seq)
            put("kind", "message")
            put("id", id)
            put("auth", "token")
            put(
                "from",
                buildJsonObject {
                    put("name", fromName)
                    senderId?.let { put("claimedName", it) }
                    put("check", "registered")
                    senderAddress?.let { put("address", it) }
                },
            )
            put("text", text)
        }
        val prev = if (Files.exists(journalFile)) Files.readString(journalFile) else ""
        Files.writeString(journalFile, "$prev$row\n")
    }
}
