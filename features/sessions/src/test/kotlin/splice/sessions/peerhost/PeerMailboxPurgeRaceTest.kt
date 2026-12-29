// NEW: Dec 29, 2026: DELETE /api/peers/{name}?purge=true while the same name is registered again. The old mailbox goes
// and the new registration's stays whole, whichever of the two the store takes first.
package splice.sessions.peerhost

import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.PeerIoGuard
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerManagementRoutes
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peercontrol.ShareTailnetSends
import splice.sessions.peercontrol.TailnetPeerRows
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val PEER = "research"

// why: enough files that deleting them one by one outlasts a register, as a mailbox on a slow disk does.
private const val OLD_FILES = 20_000

// why: bounds a wait on a purge that never lets go of the mailbox.
private const val GONE_WAIT_SECONDS = 30L

class PeerMailboxPurgeRaceTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { PeerStore(dir.resolve("settings")) }
    private val mail by lazy { PeerMailbox(store, dir.resolve("state"), LogSink {}) }
    private val files by lazy { PeerStateFiles(dir.resolve("state"), PEER) }
    private val request by lazy { PeerRequest(PEER, dir.toString(), listOf("*")) }

    /** The route as the control server mounts it; [waits] completes once the request waits for the store or ended. */
    private fun ApplicationTestBuilder.serve(helpers: PeerHelpers?, waits: CompletableFuture<Unit>) {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()
            override fun list(): SessionListing = SessionListing(read())
        }
        val services = PeerServices(helpers, mail)
        val parts = PeerParts(store, registry, null, PeerServiceSource { services }, LogSink {})
        val rows = TailnetPeerRows(parts, ShareTailnetSends(parts))
        val manage = PeerManagementRoutes(parts, PeerSendRate(), PeerLimits(store), rows)
        application {
            routing {
                delete("/api/peers/{name}") {
                    try {
                        coroutineScope {
                            launch(start = CoroutineStart.UNDISPATCHED) { manage.revoke(call) }
                            waits.complete(Unit)
                        }
                    } catch (failure: IllegalStateException) {
                        call.respondText(failure.message.orEmpty(), status = HttpStatusCode.InternalServerError)
                    }
                }
            }
        }
    }

    @Test
    fun `a peer registered again while its old mailbox is deleted keeps what it writes`() = testApplication {
        store.register(request, emptySet())
        Files.createDirectories(files.dir)
        // The walk deletes in reverse order, so the lock goes before every one of these.
        repeat(OLD_FILES) { Files.createFile(files.dir.resolve("a-$it")) }
        Files.createFile(files.lock)
        serve(helpers = null, waits = CompletableFuture())
        val update = buildJsonObject { put("text", "the new peer's own") }

        val purged = coroutineScope {
            val purge = async(Dispatchers.IO) { client.delete("/api/peers/$PEER?purge=true") }
            withContext(Dispatchers.IO) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GONE_WAIT_SECONDS)
                while (Files.exists(files.lock)) {
                    check(System.nanoTime() < deadline) { "the old mailbox was never taken away" }
                    Thread.onSpinWait()
                }
                store.register(request, emptySet())
                mail.progress.record(PEER, update)
            }
            purge.await()
        }

        assertEquals(HttpStatusCode.OK, purged.status, purged.bodyAsText())
        assertEquals(listOf(update), mail.progress.records(PEER))
        assertEquals(listOf(PEER), Files.list(files.dir.parent).use { it.toList() }.map { it.fileName.toString() })
    }

    @Test
    fun `a purge that meets a register being written leaves the mailbox to it`() = testApplication {
        store.register(request, emptySet())
        Files.createDirectories(files.dir)
        Files.writeString(files.helperLog, "kept\n")
        val writing = CountDownLatch(1)
        val written = CountDownLatch(1)
        // The name is asked for again as soon as its helper stops, which is before the purge.
        val again = object : PeerHelpers {
            override suspend fun start(name: String): Long? = null
            override suspend fun stop(name: String) {
                store.folder.ioGuard = PeerIoGuard { _, _ ->
                    writing.countDown()
                    written.await()
                }
                CompletableFuture.runAsync { runBlocking { store.register(request, emptySet()) } }
                writing.await()
            }
            override fun reload(name: String) = Unit
            override fun running(name: String): RunningHelper? = null
        }
        val waits = CompletableFuture<Unit>()
        serve(again, waits)

        val purged = coroutineScope {
            val purge = async(Dispatchers.IO) { client.delete("/api/peers/$PEER?purge=true") }
            withContext(Dispatchers.IO) { waits.get(GONE_WAIT_SECONDS, TimeUnit.SECONDS) }
            written.countDown()
            purge.await()
        }

        assertNotNull(store.get(PEER))
        assertTrue(Files.exists(files.helperLog), "the registered peer's mailbox was deleted")
        assertEquals("Peer registered again; the new mailbox was not purged", purged.bodyAsText())
    }
}
