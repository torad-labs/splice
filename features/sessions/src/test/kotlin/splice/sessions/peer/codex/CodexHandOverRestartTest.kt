// What a codex peer hands its thread first after its last helper stopped partway, over the app-server's real Unix
// socket: never a message Codex already answered for, whatever became of the cursor, and the next one still goes.
package splice.sessions.peer.codex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.note.PeerNoteSocket
import splice.sessions.peer.helper.HelperSetup
import splice.sessions.peer.helper.HelperStart
import splice.sessions.peer.helper.PeerHelper
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.journal.JournalAdmission
import splice.sessions.peer.journal.JournalRecords
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SenderCheck
import splice.sessions.peerhost.codex.CodexPeerParts
import splice.sessions.peerhost.codex.CodexPeerRun
import splice.sessions.peerhost.codex.CodexStandInAppServer
import splice.sessions.peerhost.codex.WAIT_S
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val THREAD = "019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f"

class CodexHandOverRestartTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }

    /** The peer's journal as its last helper left it, and the file its Codex cursor is in. */
    private inner class LastHelper(val state: Path) {
        val journal = PeerJournal(state, log)
        val ledger = CodexLedger(journal)

        fun receive(id: String, text: String = "run the gate"): CodexMessage {
            val gary = SenderCheck("gary", "s-gary", "uds:${dir.resolve("gary.sock")}", "gary", registered = true)
            val entry = JournalRecords.MessageEntry(id, gary, null, text, text.length)
            val journaled = assertInstanceOf(JournalAdmission.Journaled::class.java, journal.appendMessage(entry))
            return CodexMessage(journaled.seq, id)
        }

        fun handOver(message: CodexMessage) {
            ledger.step(message, CodexOutcome.ISSUING)
            ledger.step(message, CodexOutcome.STARTED, "turn-0")
        }

        fun garbleCursor() {
            Files.writeString(state.resolve("codex.cursor"), "x")
        }
    }

    /** The id of the first message the next helper hands the thread, after the last one left what [before] does. */
    private fun firstHandedOver(peer: String, before: LastHelper.() -> Unit): String? {
        val home = dir.resolve("codex")
        val binding = CodexBinding(THREAD, home.toString(), null)
        val settings = dir.resolve("settings")
        val named = peer.takeUnless { it == CodexNames().peer(THREAD) }
        runBlocking {
            val store = PeerStore(settings)
            if (named != null) store.register(PeerRequest(named, dir.toString(), listOf("*")), emptySet())
            store.attachCodex(CodexRequest(binding, dir.toString(), named))
        }
        val uid = (Files.getAttribute(dir, "unix:uid") as Int).toLong()
        val sockets = PeerSockets(dir.resolve("run"), uid, System.getProperty("user.name"))
        val registry = Files.createDirectories(dir.resolve("registry"))
        val setup = HelperSetup(peer, settings, dir.resolve("state"), listOf(registry), sockets, "test")
        val start = PeerHelper(setup, WallClock { System.currentTimeMillis() }).start()
        val helper = assertInstanceOf(HelperStart.Started::class.java, start).helper
        try {
            LastHelper(helper.files.dir).before()
            val sender = PeerSender(helper.parts.socket.toString(), peer)
            val returns = CodexReturns(PeerNoteSocket(Dispatchers.IO), sender)
            val parts = CodexPeerParts(helper, PeerJournal(helper.files.dir, log), returns, log)
            return CodexStandInAppServer(home.resolve("app-server-control/app-server-control.sock"), THREAD).use {
                val ended = CompletableFuture<String>()
                Thread { ended.complete(runBlocking { CodexPeerRun(binding, parts).run(Dispatchers.IO) }) }
                    .apply { isDaemon = true }.start()
                val turn = it.turnStart.get(WAIT_S, TimeUnit.SECONDS)
                it.closeThread.complete(Unit)
                ended.get(WAIT_S, TimeUnit.SECONDS)
                JsonScalars.str(turn, "clientUserMessageId")
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `a message whose outcome was journaled before the cursor moved is not handed over again`() {
        val first = firstHandedOver(CodexNames().peer(THREAD)) {
            val before = receive("m-1")
            handOver(before)
            ledger.advance(before.seq)
            handOver(receive("m-2"))
            receive("m-3")
        }
        assertEquals("m-3", first)
    }

    @Test
    fun `a cursor that cannot be read hands nothing over again`() {
        val first = firstHandedOver(CodexNames().peer(THREAD)) {
            val before = receive("m-1")
            handOver(before)
            ledger.advance(before.seq)
            garbleCursor()
            receive("m-2")
        }
        assertEquals("m-2", first)
    }

    @Test
    fun `a cursor that cannot be read before any hand-over still skips the mail read before Codex came`() {
        val first = firstHandedOver("research") {
            receive("m-1")
            journal.ackThrough(Long.MAX_VALUE)
            ledger.inheritAcknowledgedInbox()
            garbleCursor()
            receive("m-2")
        }
        assertEquals("m-2", first)
    }

    @Test
    fun `an interrupted hand-over is settled however much mail came after it`() {
        val first = firstHandedOver(CodexNames().peer(THREAD)) {
            ledger.step(receive("m-1"), CodexOutcome.ISSUING)
            for (n in 1..WAITING) receive("w-$n", "x".repeat(WAITING_CHARS))
        }
        assertEquals("w-1", first)
        val outcomes = PeerJournal(dir.resolve("state/peers/${CodexNames().peer(THREAD)}"), log)
            .read(0, PAGE, setOf("codex")).items
            .filter { JsonScalars.str(it, "id") == "m-1" }
            .map { JsonScalars.str(it, "outcome") }
        assertEquals(listOf("issuing", "unconfirmed"), outcomes)
    }
}

// why: forty texts of 30,000 characters put more than a megabyte of journal after the hand-over they wait behind.
private const val WAITING = 40
private const val WAITING_CHARS = 30_000

// why: one read of the journal in this test holds a few codex records; the journal's own cap is 200.
private const val PAGE = 50
