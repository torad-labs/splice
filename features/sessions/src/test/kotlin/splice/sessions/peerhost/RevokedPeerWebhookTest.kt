// NEW: Dec 29, 2026: a helper whose peer is revoked while its webhook reload waits pushes nothing more: a message that
// still arrives on its socket is journaled and no push is tried, or recorded as failed, with files that are gone.
package splice.sessions.peerhost

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.sessions.peer.helper.HelperSetup
import splice.sessions.peer.helper.HelperStart
import splice.sessions.peer.helper.PeerHelper
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val PEER = "research"

// why: bounds a wait on the socket and the webhook receiver, which answer at once on a healthy machine.
private const val ARRIVAL_SECONDS = 30L

@OptIn(ExperimentalCoroutinesApi::class)
class RevokedPeerWebhookTest {
    private val scheduler = TestCoroutineScheduler()

    /** Runs what the helper has to do now, until [done]. */
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ARRIVAL_SECONDS)
        while (!done()) {
            check(System.nanoTime() < deadline) { "$what never happened" }
            scheduler.runCurrent()
            Thread.onSpinWait()
        }
    }

    private fun write(socket: Path, id: String) {
        val frame = """{"type":"user","msg_id":"$id","message":{"role":"user","content":"hello"}}""" + "\n"
        SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { it.write(ByteBuffer.wrap(frame.toByteArray())) }
    }

    @Test
    fun `a message that arrives after the revoke is not pushed`(@TempDir dir: Path) {
        val receiver = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        receiver.createContext("/") { exchange ->
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_NO_CONTENT, -1)
            exchange.close()
        }
        receiver.start()
        val url = "http://127.0.0.1:${receiver.address.port}"
        val store = PeerStore(dir.resolve("settings"))
        runBlocking {
            store.register(PeerRequest(PEER, dir.toString(), listOf("*")), emptySet())
            store.setWebhook(PEER, "$url/first", bearer = null)
        }
        val setup = HelperSetup(
            name = PEER,
            settingsDir = dir.resolve("settings"),
            stateDir = dir.resolve("state"),
            registryDirs = listOf(Files.createDirectories(dir.resolve("registry"))),
            sockets = PeerSockets(dir.resolve("run"), uid = null, user = System.getProperty("user.name")),
            version = "test",
        )
        val start = PeerHelper(setup, WallClock { System.currentTimeMillis() }).start()
        val helper = assertInstanceOf(HelperStart.Started::class.java, start).helper
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        val stop = CompletableDeferred<Unit>()
        val journal = PeerJournal(PeerStateFiles(dir.resolve("state"), PEER).dir, LogSink {})
        try {
            val loops = HelperLoops(setup, helper, scope, stop)
            loops.start()
            scheduler.runCurrent()
            write(helper.parts.socket, "m-1")
            until("the first push") { journal.lastWebhookOutcome() == "pushed" }

            runBlocking { store.setWebhook(PEER, "$url/second", bearer = null) }
            loops.look()
            runBlocking { store.revoke(PEER) }
            until("the helper's stop") { stop.isCompleted }
            write(helper.parts.socket, "m-2")
            until("the second message") { journal.counts().total == 2L }
            scheduler.runCurrent()

            assertEquals("pushed", journal.lastWebhookOutcome(), "a push was tried for a peer that is gone")
            assertTrue(stop.isCompleted)
        } finally {
            scope.cancel()
            helper.close()
            receiver.stop(0)
        }
    }
}
