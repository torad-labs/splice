// A peer's webhook set to another receiver while the one before it is still being pushed to: each receiver gets the
// bearer and the signature that were set for it and never the other's, also when the change could not be saved. A clear
// that could not remove a credential file is still a clear.
package splice.sessions.peer.store

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.webhook.WebhookPusher
import splice.sessions.peer.webhook.WebhookSignature
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.PeerWebhookRoutes
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue

private const val PEER = "gary"
private const val WEBHOOK = "/api/peers/{name}/webhook"

/** What one push presented: its bearer, and its body as signed. */
private class Pushed(val authorization: String?, val timestamp: Long, val signature: String, val body: ByteArray) {
    fun signedWith(secret: String): Boolean = signature == WebhookSignature.header(secret, timestamp, body)
}

/** A webhook receiver on this machine, which takes every push. */
private class Receiver : AutoCloseable {
    val pushes = LinkedBlockingQueue<Pushed>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: String get() = "http://127.0.0.1:${server.address.port}/hook"

    init {
        server.createContext("/hook") { exchange ->
            val headers = exchange.requestHeaders
            pushes += Pushed(
                headers.getFirst("Authorization"),
                headers.getFirst("X-Splice-Timestamp").toLong(),
                headers.getFirst("X-Splice-Signature"),
                exchange.requestBody.readBytes(),
            )
            exchange.sendResponseHeaders(HttpStatusCode.NoContent.value, -1)
            exchange.close()
        }
        server.start()
    }

    override fun close() = server.stop(0)
}

class PeerWebhookSwapTest {
    @TempDir
    lateinit var dir: Path

    private val log = LogSink {}
    private val first = Receiver()
    private val second = Receiver()
    private val settings by lazy { dir.resolve("settings") }
    private val store by lazy { PeerStore(settings) }
    private val secretFile by lazy { store.dir(PEER).resolve("webhook.secret") }

    @BeforeEach
    fun register() {
        val request = PeerRequest(PEER, dir.toString(), listOf("*"))
        val answer = runBlocking { store.register(request, emptySet()) }
        assertInstanceOf(PeerRegistration.Registered::class.java, answer)
    }

    @AfterEach
    fun close() {
        first.close()
        second.close()
    }

    /** The webhook routes as the control server mounts them, which answers a route that failed with 500. */
    private fun ApplicationTestBuilder.serve() {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()

            override fun list(): SessionListing = SessionListing(read())
        }
        val services = PeerServices(mail = PeerMailbox(store, dir.resolve("state"), log))
        val routes = PeerWebhookRoutes(PeerParts(store, registry, null, PeerServiceSource { services }, log))
        application {
            routing {
                put(WEBHOOK) { answered(call) { routes.set(call) } }
                delete(WEBHOOK) { answered(call) { routes.clear(call) } }
                post("$WEBHOOK/test") { answered(call) { routes.test(call) } }
            }
        }
    }

    private suspend fun answered(call: ApplicationCall, route: suspend () -> Unit) = try {
        route()
    } catch (failure: IOException) {
        call.respondText(failure.toString(), status = HttpStatusCode.InternalServerError)
    }

    private suspend fun ApplicationTestBuilder.set(receiver: Receiver, bearer: String): HttpResponse {
        val file = Files.writeString(dir.resolve("$bearer.txt"), bearer)
        return client.put("/api/peers/$PEER/webhook") {
            setBody("""{"url": "${receiver.url}", "bearerFile": "$file"}""")
        }
    }

    /** The pusher a helper runs on the config [from] holds now: it stays on it until the helper reads peer.json again. */
    private fun pusher(from: PeerStore): WebhookPusher = WebhookPusher(
        checkNotNull(from.get(PEER)),
        PeerJournal(dir.resolve("helper"), log),
        from.dir(PEER),
        WebhookPusher.Wait { },
        log,
    )

    @Test
    fun `a push still running for the old receiver carries the old bearer and signature, and the new one its own`() =
        testApplication {
            serve()
            assertEquals(HttpStatusCode.OK, set(first, "bearer-a").status)
            val oldSecret = Files.readString(secretFile).trim()
            val running = pusher(store)

            val changed = set(second, "bearer-b")
            assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
            val newSecret = Files.readString(secretFile).trim()
            assertInstanceOf(WebhookPusher.Attempt.Pushed::class.java, running.test())
            client.post("/api/peers/$PEER/webhook/test")

            val toFirst = first.pushes.single()
            assertEquals("Bearer bearer-a", toFirst.authorization, "the old receiver was handed the new one's bearer")
            assertTrue(toFirst.signedWith(oldSecret), "the old receiver can still check the push")
            val toSecond = second.pushes.single()
            assertEquals("Bearer bearer-b", toSecond.authorization)
            assertTrue(toSecond.signedWith(newSecret), "webhook.secret is the secret the pushes are signed with")
        }

    @Test
    fun `a change that could not be saved leaves the old receiver its own bearer and secret`() = testApplication {
        serve()
        set(first, "bearer-a")
        val oldSecret = Files.readString(secretFile).trim()
        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_METADATA) throw IOException("no space left on device")
        }

        assertEquals(HttpStatusCode.InternalServerError, set(second, "bearer-b").status)
        // A restart reads what the disk holds.
        assertInstanceOf(WebhookPusher.Attempt.Pushed::class.java, pusher(PeerStore(settings)).test())

        val push = first.pushes.single()
        assertEquals("Bearer bearer-a", push.authorization, "the old receiver was handed the new one's bearer")
        assertTrue(push.signedWith(oldSecret))
        assertEquals(oldSecret, Files.readString(secretFile).trim(), "its receiver still checks with webhook.secret")
    }

    @Test
    fun `a clear that cannot remove a credential file has cleared the webhook, and a second clear removes the file`() =
        testApplication {
            serve()
            set(first, "bearer-a")
            // A folder with something in it is what an unlink refuses.
            Files.delete(secretFile)
            val stuck = Files.createFile(Files.createDirectory(secretFile).resolve("stuck"))

            assertEquals(HttpStatusCode.InternalServerError, client.delete("/api/peers/$PEER/webhook").status)
            val test = client.post("/api/peers/$PEER/webhook/test")
            assertEquals(HttpStatusCode.Conflict, test.status, test.bodyAsText())

            Files.delete(stuck)
            assertEquals(HttpStatusCode.OK, client.delete("/api/peers/$PEER/webhook").status)
            val left = Files.list(store.dir(PEER)).use { files -> files.map { it.fileName.toString() }.toList() }
            assertEquals(emptyList<String>(), left.filter { it.startsWith("webhook") })
            assertTrue(first.pushes.isEmpty(), "nothing was pushed to a cleared webhook")
        }
}
