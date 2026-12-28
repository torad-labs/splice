package splice.app.desktop

import io.ktor.server.testing.testApplication
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.steer.CoworkWakeRunner
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.ProcessCoworkWakeRunner
import splice.desktop.steer.RecoveredReceiptFactory
import splice.desktop.steer.WakeOutcome
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peerhost.PeerMailbox
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DesktopPeerDirectDeliveryTest {
    @TempDir
    lateinit var tempDir: Path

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
            retryBackoffMs = 40L,
            maxRetryBackoffMs = 80L,
        )
        try {
            delivery.deliver(
                fx.dpPeer,
                "msg-lock",
                "eli",
                "Check this when unlocked",
                DesktopPeerReceipt { status, detail -> receipts += status to detail },
            )
            withTimeout(5_000L) { while (receipts.isEmpty()) kotlinx.coroutines.yield() }
            assertEquals(listOf(DeliveryStatus.HELD to "screen locked"), receipts.toList())
            assertEquals(0L, fx.mailbox.readCursor(fx.dpPeer))

            unlocked.set(true)
            withTimeout(5_000L) {
                while (fx.mailbox.readCursor(fx.dpPeer) < 1L || receipts.size < 2) kotlinx.coroutines.yield()
            }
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
            retryBackoffMs = 5_000L,
        )
        first.deliver(
            fx.dpPeer,
            "msg-restart",
            "eli",
            "Survive restart",
            DesktopPeerReceipt { status, detail -> firstReceipts += status to detail },
        )
        withTimeout(5_000L) { while (firstReceipts.isEmpty()) kotlinx.coroutines.yield() }
        assertEquals(DeliveryStatus.HELD to "screen locked", firstReceipts.first())
        first.close()

        // Second daemon instance starts up and recovers the unread message from journal.jsonl.
        val recoveredReceipts = CopyOnWriteArrayList<Triple<String, String, DeliveryStatus>>()
        val wakes = CopyOnWriteArrayList<String>()
        val second = DesktopPeerDirectDelivery(
            steer = { null },
            mail = { fx.mailbox },
            wake = CoworkWakeRunner { _, msgId, _ ->
                wakes += msgId
                WakeOutcome.Delivered
            },
            log = LogSink {},
            store = fx.store,
            receiptFor = RecoveredReceiptFactory { _, msgId, addr ->
                DesktopPeerReceipt { status, _ -> recoveredReceipts += Triple(msgId, addr, status) }
            },
            retryBackoffMs = 40L,
        )
        try {
            second.startRecovery()
            withTimeout(5_000L) {
                while (fx.mailbox.readCursor(fx.dpPeer) < 1L || recoveredReceipts.isEmpty()) {
                    kotlinx.coroutines.yield()
                }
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
            retryBackoffMs = 40L,
            maxRetryBackoffMs = 80L,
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
                while (fx.mailbox.readCursor(fx.dpPeer) < 1L || !delivered()) kotlinx.coroutines.yield()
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
            val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val releaseFirst = kotlinx.coroutines.CompletableDeferred<Unit>()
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
                retryBackoffMs = 40L,
            )
            try {
                delivery.deliver(fx.dpPeer, "msg-1", "eli", "First message", onReceipt("msg-1"))
                withTimeout(5_000L) { firstStarted.await() }
                delivery.deliver(fx.dpPeer, "msg-2", "eli", "Second message", onReceipt("msg-2"))
                assertEquals(listOf("msg-1"), order.toList(), "msg-2 must wait while msg-1 is in flight")
                releaseFirst.complete(Unit)
                withTimeout(5_000L) {
                    while (fx.mailbox.readCursor(fx.dpPeer) < 2L || receipts.size < 2) kotlinx.coroutines.yield()
                }
                assertEquals(1, maxConcurrent.get(), "messages to one chat must never overlap")
                assertEquals(listOf("msg-1", "msg-2"), order.toList())

                delivery.deliver(fx.dpPeer, "msg-3", "eli", "Already landed", onReceipt("msg-3"))
                withTimeout(5_000L) {
                    val done = { receipts.any { it == ("msg-3" to DeliveryStatus.DELIVERED) } }
                    while (fx.mailbox.readCursor(fx.dpPeer) < 3L || !done()) kotlinx.coroutines.yield()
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
            retryBackoffMs = 40L,
        )
        try {
            delivery.deliver(
                fx.dpPeer,
                "msg-arch",
                "eli",
                "Chat archived",
                DesktopPeerReceipt { status, detail -> receipts += status to detail },
            )
            withTimeout(5_000L) { while (receipts.isEmpty()) kotlinx.coroutines.yield() }
            assertEquals(DeliveryStatus.DROPPED, receipts.single().first)
            assertEquals(0, wakes.get())
            assertEquals(1L, fx.mailbox.readCursor(fx.dpPeer))
        } finally {
            delivery.close()
        }
    }

    private data class PeerFixture(
        val dpPeer: String,
        val store: PeerStore,
        val mailbox: PeerMailbox,
        val journalFile: Path,
        val auditFile: Path,
        val chatFile: Path,
    ) {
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
        val acctDir = Files.createDirectories(root.resolve("local-agent-mode-sessions/01234567/89abcdef"))
        val spaceId = "space-$tag"
        Files.writeString(acctDir.resolve("spaces.json"), """{"spaces":[{"id":"$spaceId","name":"Work"}]}""")
        val shortId = "12345678"
        val localId = "local_$shortId-0000-0000-0000-000000000000"
        val chatFile = acctDir.resolve("$localId.json")
        val chatDir = Files.createDirectories(acctDir.resolve(shortId))
        val hostCwd = Files.createDirectories(chatDir.resolve("host-cwd"))
        val auditFile = chatDir.resolve("audit.jsonl")
        Files.writeString(
            chatFile,
            """{"sessionId":"$localId","spaceId":"$spaceId","hostLoopMode":true,"isArchived":false}""",
        )
        val suffix = UUID.nameUUIDFromBytes("$chatFile:\"$spaceId\"".toByteArray())
            .toString().replace("-", "").take(28)
        val dpPeer = "dp-$suffix"
        val store = PeerStore(root.resolve("settings"))
        store.register(PeerRequest(name = dpPeer, cwd = hostCwd.toString(), sendTo = listOf("*")), emptySet())
        val stateDir = root.resolve("state")
        val peerDir = Files.createDirectories(stateDir.resolve("peers/$dpPeer"))
        val mailbox = PeerMailbox(store, stateDir, LogSink {})
        return PeerFixture(dpPeer, store, mailbox, peerDir.resolve("journal.jsonl"), auditFile, chatFile)
    }
}
