// Two requests that met a peer store at a bad moment or with bad text: a send limit set while the peer's key is being
// rotated, when the peer is off the store's list for as long as that takes, and a working directory no path can spell.
package splice.sessions.peer.store

import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peercontrol.PeerLimitRoute
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerRegisterRoute
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

private const val PEERS = "/api/peers"
private const val PEER = "gary"

// How long a limit that does not wait for the rotation is given to be answered, before the rotation goes on.
private const val ANSWERS_WITHOUT_WAITING_MS = 1_000L

class PeerRequestEdgesTest {
    @TempDir
    lateinit var dir: Path

    private val settings by lazy { dir.resolve("settings") }
    private val store by lazy { PeerStore(settings) }

    /** The register and limit routes as the control server mounts them. */
    private fun ApplicationTestBuilder.serve() {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()

            override fun list(): SessionListing = SessionListing(read())
        }
        val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink {})
        val limits = PeerLimits(store)
        application {
            routing {
                post(PEERS) { PeerRegisterRoute(parts).register(call) }
                put("$PEERS/{name}/limit") { PeerLimitRoute(parts, limits).set(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.limit(): HttpResponse =
        client.put("$PEERS/$PEER/limit") { setBody("""{"perMinute": 120, "burst": 40}""") }

    @Test
    fun `a limit set while the peer's key is rotated waits for it and is kept`() = testApplication {
        serve()
        val request = PeerRequest(PEER, dir.toString(), listOf("*"))
        assertInstanceOf(PeerRegistration.Registered::class.java, store.register(request, emptySet()))
        val rotating = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_KEY) {
                rotating.countDown()
                goOn.await()
            }
        }

        val reply = coroutineScope {
            val rotation = async(Dispatchers.IO) { store.rotate(PEER) }
            withContext(Dispatchers.IO) { rotating.await() }
            val asked = async { limit() }
            val early = withTimeoutOrNull(ANSWERS_WITHOUT_WAITING_MS) { asked.await() }
            goOn.countDown()
            assertNotNull(rotation.await())
            early ?: asked.await()
        }

        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        assertEquals(PeerLimit(120, 40), PeerLimits(PeerStore(settings)).of(PEER), "a restart finds it")
    }

    @Test
    fun `a working directory no path can spell is refused with 400 and nothing is written`() = testApplication {
        serve()

        val reply = client.post(PEERS) { setBody("""{"name": "$PEER", "cwd": "/tmp/\u0000"}""") }

        assertEquals(HttpStatusCode.BadRequest, reply.status, reply.bodyAsText())
        assertTrue("cwd must be an absolute path to a directory" in reply.bodyAsText(), reply.bodyAsText())
        assertFalse(Files.exists(store.dir(PEER)))
    }
}
