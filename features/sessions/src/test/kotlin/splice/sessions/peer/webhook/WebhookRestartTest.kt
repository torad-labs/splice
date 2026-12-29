// What a webhook's receiver gets first after the peer's helper stopped between the record of a finished push and the
// cursor: the message after it, over HTTP, and never the finished one again.
package splice.sessions.peer.webhook

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.journal.JournalAdmission
import splice.sessions.peer.journal.JournalRecords
import splice.sessions.peer.journal.PEER_OUTCOME_FAILED
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerKeyRef
import splice.sessions.peer.store.PeerWebhook
import splice.sessions.peer.store.SenderCheck
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebhookRestartTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink { }
    private val journal by lazy { PeerJournal(dir.resolve("state"), log) }

    /** The journal seq of each push the receiver took, in order. */
    private val taken = LinkedBlockingQueue<Long>()

    private val receiver = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/hook") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(204, -1)
                taken += it.requestHeaders.getFirst("X-Splice-Delivery").toLong()
            }
        }
        start()
    }

    @AfterEach
    fun stopReceiver() {
        receiver.stop(0)
    }

    private fun receive(id: String, text: String = "run the gate"): Long {
        val gary = SenderCheck("gary", "s-gary", "uds:/tmp/gary.sock", "gary", registered = true)
        val entry = JournalRecords.MessageEntry(id, gary, null, text, text.length)
        return assertInstanceOf(JournalAdmission.Journaled::class.java, journal.appendMessage(entry)).seq
    }

    /** The last helper stopped here: the sixth failure of the push of [seq] is journaled, and the cursor is still at
     *  [cursor], the message before it. */
    private fun stopAfterRecord(seq: Long, cursor: Long) {
        journal.cursors.advanceWebhook(cursor)
        journal.appendWebhook(JournalRecords.WebhookEntry(seq, PEER_OUTCOME_FAILED, 500, 6, "the receiver is down"))
    }

    /** The first push the next helper's pusher makes, over a journal opened anew. */
    private fun firstPush(): Long? {
        val settings = Files.createDirectories(dir.resolve("settings"))
        Files.writeString(settings.resolve("webhook.secret"), "secret")
        val url = "http://127.0.0.1:${receiver.address.port}/hook"
        val webhook = PeerWebhook(url, enabled = true, secretFile = "webhook.secret", bearerFile = null)
        val config = PeerConfig("harbor", "s-harbor", 1L, dir.toString(), PeerKeyRef("k", "h"), listOf("*"), webhook)
        val wait = WebhookPusher.Wait { error("the receiver takes every push, so none is retried") }
        val pusher = WebhookPusher(config, PeerJournal(dir.resolve("state"), log), settings, wait, log)
        return runBlocking(Dispatchers.IO) {
            val pushing = pusher.start(this)
            val first = taken.poll(DEADLINE_S, TimeUnit.SECONDS)
            pushing.cancelAndJoin()
            first
        }
    }

    @Test
    fun `a push whose end was journaled before the cursor moved is not made again`() {
        val before = receive("m-1")
        stopAfterRecord(receive("m-2"), cursor = before)
        val next = receive("m-3")
        assertEquals(next, firstPush())
    }

    @Test
    fun `a finished push is not made again however much mail came after it`() {
        val before = receive("m-1")
        stopAfterRecord(receive("m-2"), cursor = before)
        val waiting = (1..WAITING).map { receive("w-$it", "x".repeat(WAITING_CHARS)) }
        assertEquals(waiting.first(), firstPush())
    }
}

// why: a deadline for one push over loopback, long enough for a loaded machine.
private const val DEADLINE_S = 30L

// why: forty texts of 30,000 characters put more than a megabyte of journal after the push they wait behind.
private const val WAITING = 40
private const val WAITING_CHARS = 30_000
