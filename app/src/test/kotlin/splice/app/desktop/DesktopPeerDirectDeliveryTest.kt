package splice.app.desktop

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.app.control.peer.PeersMount
import splice.core.config.Knob
import splice.core.failure.HeadVoice
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.steer.CoworkWakeRunner
import splice.desktop.steer.DesktopDeliveryTiming
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.ProcessCoworkWakeRunner
import splice.desktop.steer.RecoveredReceiptFactory
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.desktop.steer.SteerDelivery
import splice.desktop.steer.WakeOutcome
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.store.DeliveryStatus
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
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.memory.JvmHeap
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DesktopPeerDirectDeliveryTest {
    @TempDir
    lateinit var tempDir: Path

    private val fastTiming = DesktopDeliveryTiming(
        retryBackoffMs = 40L,
        maxQuietBackoffMs = 80L,
        maxErrorBackoffMs = 200L,
        steerStatusPollMs = 40L,
        unknownAuditWaitMs = 120L,
        unknownAuditStepMs = 30L,
    )

    @Test
    fun `locked screen stays waiting with reason, then delivers once when unlocked`() = testApplication {
        val fx = peerFixture("locked")
        fx.writeJournal(1L, "msg-lock", "eli", "Check this when unlocked")
        val unlocked = AtomicBoolean(false)
        val attempts = AtomicInteger(0)
        val receipts = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, _, listener ->
                attempts.incrementAndGet()
                if (!unlocked.get()) {
                    listener.onWaiting("screen locked")
                    WakeOutcome.Waiting("screen locked")
                } else {
                    WakeOutcome.Delivered
                }
            },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            delivery.deliver(
                fx.dpPeer,
                "msg-lock",
                "eli",
                "Check this when unlocked",
                DesktopPeerReceipt { status, detail -> receipts += status to detail },
            )
            withTimeout(5_000L) { while (receipts.isEmpty()) yield() }
            assertEquals(listOf(DeliveryStatus.HELD to "screen locked"), receipts.toList())
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))

            unlocked.set(true)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L || receipts.size < 2) yield() }
            assertEquals(
                listOf(DeliveryStatus.HELD to "screen locked", DeliveryStatus.DELIVERED to null),
                receipts.toList(),
            )
            assertTrue(attempts.get() >= 2)
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `daemon restart while waiting recovers unread messages from journal and delivers once`() = testApplication {
        val fx = peerFixture("restart")
        fx.writeJournal(1L, "msg-restart", "eli", "Survive restart", senderAddress = "uds:/tmp/sender.sock")
        val firstReceipts = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
        val first = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, _, listener ->
                listener.onWaiting("screen locked")
                WakeOutcome.Waiting("screen locked")
            },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming.copy(retryBackoffMs = 5_000L),
        )
        first.deliver(
            fx.dpPeer,
            "msg-restart",
            "eli",
            "Survive restart",
            DesktopPeerReceipt { status, detail -> firstReceipts += status to detail },
        )
        withTimeout(5_000L) { while (firstReceipts.isEmpty()) yield() }
        assertEquals(DeliveryStatus.HELD to "screen locked", firstReceipts.first())
        first.close()

        val recoveredReceipts = CopyOnWriteArrayList<Triple<String, String, DeliveryStatus>>()
        val wakes = CopyOnWriteArrayList<String>()
        val helperReady = AtomicBoolean(false)
        val second = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, msgId, _ ->
                // Simulate helper finishing startup after startRecovery() already enqueued the message.
                helperReady.set(true)
                wakes += msgId
                WakeOutcome.Delivered
            },
            log = LogSink {},
            store = fx.store,
            receiptFor = RecoveredReceiptFactory { _, msgId, addr ->
                if (!helperReady.get()) {
                    null
                } else {
                    DesktopPeerReceipt { status, _ -> recoveredReceipts += Triple(msgId, addr, status) }
                }
            },
            timing = fastTiming,
        )
        try {
            second.startRecovery()
            withTimeout(5_000L) {
                while (fx.mailbox.readCursor(fx.dpPeer) < 1L || recoveredReceipts.isEmpty()) yield()
            }
            assertEquals(listOf("msg-restart"), wakes.toList())
            assertEquals(
                listOf(Triple("msg-restart", "uds:/tmp/sender.sock", DeliveryStatus.DELIVERED)),
                recoveredReceipts.toList(),
            )
        } finally {
            second.close()
        }
    }

    @Test
    fun `hanging wake process is killed at timeout and retried until delivered`() = testApplication {
        val fx = peerFixture("hang")
        fx.writeJournal(1L, "msg-hang", "eli", "Recover from hung wake")
        val marker = tempDir.resolve("wake-attempt.count")
        val script = tempDir.resolve("fake-splice-cowork.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            if [ ! -f "$marker" ]; then
              echo 1 > "$marker"
              echo "Screen is locked"
              sleep 30
              exit 1
            fi
            exit 0
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        val env = EnvReader { key -> if (key == "SPLICE_COWORK_BIN") script.toString() else null }
        val runner = ProcessCoworkWakeRunner(env, LogSink {}, timeoutMs = 400L)
        val receipts = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = runner,
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            delivery.deliver(
                fx.dpPeer,
                "msg-hang",
                "eli",
                "Recover from hung wake",
                DesktopPeerReceipt { status, detail -> receipts += status to detail },
            )
            withTimeout(10_000L) {
                val delivered = { receipts.any { it.first == DeliveryStatus.DELIVERED } }
                while (fx.mailbox.readCursor(fx.dpPeer) < 1L || !delivered()) yield()
            }
            assertTrue(receipts.any { it == (DeliveryStatus.HELD to "screen locked") })
            assertEquals(DeliveryStatus.DELIVERED to null, receipts.last())
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `two messages to the same ended chat deliver in order one at a time and skip messages already in audit`() =
        testApplication {
            val fx = peerFixture("ordered")
            fx.writeJournal(1L, "msg-1", "eli", "First message")
            fx.writeJournal(2L, "msg-2", "eli", "Second message")
            fx.writeJournal(3L, "msg-3", "eli", "Already landed")
            val inFlight = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val order = CopyOnWriteArrayList<String>()
            val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val landed = """{"type":"user","uuid":"u-landed","message":{"role":"user","content":""" +
                """"Message from the session eli:\n\nAlready landed"}}"""
            val onReceipt: (String) -> DesktopPeerReceipt = { id ->
                DesktopPeerReceipt { status, _ -> receipts += id to status }
            }
            val delivery = DesktopPeerDirectDelivery(
                steer = { null },
                mail = { fx.mailbox },
                wake = CoworkWakeRunner { _, msgId, _ ->
                    val now = inFlight.incrementAndGet()
                    maxConcurrent.accumulateAndGet(now, ::maxOf)
                    order += msgId
                    if (msgId == "msg-1") {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    if (msgId == "msg-3") {
                        Files.writeString(fx.auditFile, "$landed\n")
                        inFlight.decrementAndGet()
                        WakeOutcome.Waiting("wake timed out")
                    } else {
                        inFlight.decrementAndGet()
                        WakeOutcome.Delivered
                    }
                },
                log = LogSink {},
                store = fx.store,
                timing = fastTiming,
            )
            try {
                delivery.deliver(fx.dpPeer, "msg-1", "eli", "First message", onReceipt("msg-1"))
                withTimeout(5_000L) { firstStarted.await() }
                delivery.deliver(fx.dpPeer, "msg-2", "eli", "Second message", onReceipt("msg-2"))
                assertEquals(listOf("msg-1"), order.toList(), "msg-2 must wait while msg-1 is in flight")
                releaseFirst.complete(Unit)
                withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 2L || receipts.size < 2) yield() }
                assertEquals(1, maxConcurrent.get(), "messages to one chat must never overlap")
                assertEquals(listOf("msg-1", "msg-2"), order.toList())

                delivery.deliver(fx.dpPeer, "msg-3", "eli", "Already landed", onReceipt("msg-3"))
                withTimeout(5_000L) {
                    val done = { receipts.any { it == ("msg-3" to DeliveryStatus.DELIVERED) } }
                    while (fx.mailbox.readCursor(fx.dpPeer) < 3L || !done()) yield()
                }
                assertEquals(
                    listOf("msg-1", "msg-2", "msg-3"),
                    order.toList(),
                    "already-landed message must not wake a second time",
                )
                assertTrue(receipts.contains("msg-3" to DeliveryStatus.DELIVERED))
            } finally {
                delivery.close()
            }
        }

    @Test
    fun `archived chat reports dropped and stops retrying`() = testApplication {
        val fx = peerFixture("archived")
        fx.writeJournal(1L, "msg-arch", "eli", "Chat archived")
        val archivedJson = """{"sessionId":"local_12345678-0000-0000-0000-000000000000",""" +
            """"spaceId":"space-archived","isArchived":true}"""
        Files.writeString(fx.chatFile, archivedJson)
        val wakes = AtomicInteger(0)
        val receipts = CopyOnWriteArrayList<Pair<DeliveryStatus, String?>>()
        val delivery = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, _, _ ->
                wakes.incrementAndGet()
                WakeOutcome.Delivered
            },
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
                DesktopPeerReceipt { status, detail -> receipts += status to detail },
            )
            withTimeout(5_000L) { while (receipts.isEmpty()) yield() }
            assertEquals(DeliveryStatus.DROPPED, receipts.single().first)
            assertEquals(0, wakes.get())
            assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `chat process dying after handed does not stall queue and next message still arrives`() = testApplication {
        val fx = peerFixture("dead-handed")
        fx.writeJournal(1L, "msg-dead-1", "eli", "First before crash")
        fx.writeJournal(2L, "msg-dead-2", "eli", "Second after crash")
        val nowMs = AtomicLong(10_000L)
        val steer = desktopSteer(fx, nowMs)
        val wakes = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
        val onReceipt: (String) -> DesktopPeerReceipt = { id ->
            DesktopPeerReceipt { status, _ -> receipts += id to status }
        }
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, msgId, _ ->
                wakes += msgId
                WakeOutcome.Delivered
            },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            val handed = coroutineScope {
                val poll = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                while (!steer.isListening(fx.cliId)) yield()
                delivery.deliver(fx.dpPeer, "msg-dead-1", "eli", "First before crash", onReceipt("msg-dead-1"))
                delivery.deliver(fx.dpPeer, "msg-dead-2", "eli", "Second after crash", onReceipt("msg-dead-2"))
                withTimeout(5_000L) { poll.await() }
            }
            assertTrue(handed != null, "msg-dead-1 should be handed to the live mod")

            // Mod dies without posting a receipt or polling again; advance clock past poll-silence threshold.
            nowMs.addAndGet(60_000L)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 2L || receipts.size < 2) yield() }
            assertEquals(listOf("msg-dead-1", "msg-dead-2"), wakes.toList())
            assertEquals(
                listOf("msg-dead-1" to DeliveryStatus.DELIVERED, "msg-dead-2" to DeliveryStatus.DELIVERED),
                receipts.toList(),
            )
        } finally {
            delivery.close()
        }
    }

    @Test
    fun `restart with message already handed over resolves Duplicate without hanging`() = testApplication {
        val fx = peerFixture("dup-restart")
        fx.writeJournal(1L, "msg-dup", "eli", "Already handed", senderAddress = "uds:/tmp/sender.sock")
        val nowMs = AtomicLong(10_000L)
        val steerBefore = desktopSteer(fx, nowMs)
        val delivery1 = DesktopPeerDirectDelivery(
            steer = { steerBefore },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, _, _ -> WakeOutcome.Delivered },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        val handed = coroutineScope {
            val poll = async { steerBefore.takeNext(fx.cliId, timeoutMs = 5_000L) }
            while (!steerBefore.isListening(fx.cliId)) yield()
            delivery1.deliver(fx.dpPeer, "msg-dup", "eli", "Already handed", null)
            withTimeout(5_000L) { poll.await() }
        }
        assertTrue(handed != null)
        delivery1.close()

        // Daemon restarts with persisted desktop-steer.json (msg-dup is HANDED); recovery gets Duplicate(HANDED).
        val steerAfter = desktopSteer(fx, nowMs)
        val wakes = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<DeliveryStatus>()
        val delivery2 = DesktopPeerDirectDelivery(
            steer = { steerAfter },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, msgId, _ ->
                wakes += msgId
                WakeOutcome.Delivered
            },
            log = LogSink {},
            store = fx.store,
            receiptFor = RecoveredReceiptFactory { _, _, _ ->
                DesktopPeerReceipt { status, _ -> receipts += status }
            },
            timing = fastTiming,
        )
        try {
            delivery2.startRecovery()
            // Mod comes back and reports entered on the already-handed steer ID.
            steerAfter.recordReceipt(checkNotNull(handed).id, SteerDelivery.ENTERED)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L || receipts.isEmpty()) yield() }
            assertEquals(listOf(DeliveryStatus.DELIVERED), receipts.toList())
            assertTrue(wakes.isEmpty(), "confirmed entered duplicate must not wake again")
        } finally {
            delivery2.close()
        }
    }

    @Test
    fun `unknown steer arrives once via audit when landed or via wake when absent`() = testApplication {
        val fx = peerFixture("unknown-once")
        fx.writeJournal(1L, "msg-unk-audit", "eli", "Landed before stop")
        fx.writeJournal(2L, "msg-unk-wake", "eli", "Lost on stop")
        val steer = desktopSteer(fx, AtomicLong(10_000L))
        val wakes = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<Pair<String, DeliveryStatus>>()
        val onReceipt: (String) -> DesktopPeerReceipt = { id ->
            DesktopPeerReceipt { status, _ -> receipts += id to status }
        }
        val delivery = DesktopPeerDirectDelivery(
            steer = { steer },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, msgId, _ ->
                wakes += msgId
                WakeOutcome.Delivered
            },
            log = LogSink {},
            store = fx.store,
            timing = fastTiming,
        )
        try {
            // Case A: UNKNOWN receipt, but message lands in audit.jsonl -> delivered without wake.
            val handed1 = coroutineScope {
                val poll1 = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                while (!steer.isListening(fx.cliId)) yield()
                delivery.deliver(fx.dpPeer, "msg-unk-audit", "eli", "Landed before stop", onReceipt("msg-unk-audit"))
                withTimeout(5_000L) { checkNotNull(poll1.await()) }
            }
            val landed = """{"type":"user","uuid":"u1","message":{"role":"user","content":""" +
                """"Message from the session eli:\n\nLanded before stop"}}"""
            Files.writeString(fx.auditFile, "$landed\n")
            steer.recordReceipt(handed1.id, SteerDelivery.UNKNOWN)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 1L || receipts.size < 1) yield() }
            assertTrue(wakes.isEmpty(), "UNKNOWN message found in audit.jsonl must not wake")

            // Case B: UNKNOWN receipt and NOT in audit.jsonl -> falls through to wake and delivers once.
            val handed2 = coroutineScope {
                val poll2 = async { steer.takeNext(fx.cliId, timeoutMs = 5_000L) }
                while (!steer.isListening(fx.cliId)) yield()
                delivery.deliver(fx.dpPeer, "msg-unk-wake", "eli", "Lost on stop", onReceipt("msg-unk-wake"))
                withTimeout(5_000L) { checkNotNull(poll2.await()) }
            }
            steer.recordReceipt(handed2.id, SteerDelivery.UNKNOWN)
            withTimeout(5_000L) { while (fx.mailbox.readCursor(fx.dpPeer) < 2L || receipts.size < 2) yield() }
            assertEquals(listOf("msg-unk-wake"), wakes.toList())
            assertEquals(
                listOf("msg-unk-audit" to DeliveryStatus.DELIVERED, "msg-unk-wake" to DeliveryStatus.DELIVERED),
                receipts.toList(),
            )
        } finally {
            delivery.close()
        }
    }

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
                PeerRequest(name = "eli", cwd = root.toString(), sendTo = listOf("*")),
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

    private fun desktopSteer(fx: PeerFixture, nowMs: AtomicLong): DesktopSteer {
        val paths = SignedSteerPaths(fx.stateDir, fx.xdg)
        return DesktopSteer(
            fx.stateDir.resolve("desktop-steer.json"),
            SignedSteerVerifier(paths.keyPaths()),
            paths = paths,
            clock = { nowMs.get() },
            waitForModMs = 0L,
        )
    }

    private data class PeerFixture(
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
        fun writeJournal(seq: Long, id: String, fromName: String, text: String, senderAddress: String? = null) {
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

    private suspend fun peerFixture(tag: String): PeerFixture {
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
        return PeerFixture(dpPeer, cliId, root, store, mailbox, auditFile, chatFile)
    }
}
