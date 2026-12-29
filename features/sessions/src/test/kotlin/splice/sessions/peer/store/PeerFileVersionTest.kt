// A peer.json a later Splice wrote in a layout this one does not know. Its fields can still read as today's, so only its
// version tells: the peer is not used, a register under its name is refused, and the file stays byte for byte as it was.
package splice.sessions.peer.store

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerRegisterRoute
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path

private const val PEERS = "/api/peers"

class PeerFileVersionTest {
    @TempDir
    lateinit var dir: Path

    private val settings by lazy { dir.resolve("settings") }
    private val peerJson by lazy { settings.resolve("peers/gary/peer.json") }

    /** `gary` as registered, with peer.json's opening `"v":1` replaced by [opening]; its key. */
    private fun onDisk(opening: String): String {
        val request = PeerRequest("gary", dir.toString(), listOf("*"))
        val answer = runBlocking { PeerStore(settings).register(request, emptySet()) }
        val registered = assertInstanceOf(PeerRegistration.Registered::class.java, answer)
        val written = Files.readString(peerJson)
        Files.writeString(peerJson, written.replaceFirst("\"v\":1", opening))
        return Files.readString(registered.keyFile).trim()
    }

    /** The register route as the control server mounts it, over [store], asked for `gary` with another send scope. */
    private suspend fun ApplicationTestBuilder.registerAgain(store: PeerStore): HttpResponse {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()

            override fun list(): SessionListing = SessionListing(read())
        }
        val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink {})
        application { routing { post(PEERS) { PeerRegisterRoute(parts).register(call) } } }
        return client.post(PEERS) { setBody("""{"name": "gary", "cwd": "$dir", "sendTo": ["walk-a"]}""") }
    }

    @Test
    fun `a peer json of a later version is not used and a register leaves it as it is`() = testApplication {
        val key = onDisk("\"v\":2,\"policy\":\"theirs\"")
        val theirs = Files.readString(peerJson)
        val store = PeerStore(settings)

        val reply = registerAgain(store)

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertEquals(theirs, Files.readString(peerJson), "the later version's file was rewritten in today's layout")
        assertNull(store.principal("Bearer $key"), "a registration this splice cannot read opens no route")
    }

    @Test
    fun `a peer json of today's version, or with none written, is brought up to date by a register`() {
        for (opening in listOf("\"v\":1", "\"was\":\"unversioned\"")) {
            Files.deleteIfExists(peerJson.resolveSibling("peer.key"))
            Files.deleteIfExists(peerJson)
            Files.deleteIfExists(peerJson.parent)
            onDisk(opening)
            val before = Files.readString(peerJson)

            testApplication {
                val reply = registerAgain(PeerStore(settings))

                assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
                assertNotEquals(before, Files.readString(peerJson))
            }
        }
    }
}
