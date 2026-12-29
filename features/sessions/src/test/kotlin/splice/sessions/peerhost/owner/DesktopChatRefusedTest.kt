// NEW: Dec 29, 2026: a send to a Claude Desktop project chat that is there but cannot be registered as a peer says why,
// and starts no helper for it.
package splice.sessions.peerhost.owner

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerHelpers
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerSendRoute
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.RunningHelper
import splice.sessions.peercontrol.ShareTailnetSends
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val SUFFIX_LENGTH = 28
private const val SESSION = "local_12345678-0000-0000-0000-000000000000"

class DesktopChatRefusedTest {
    @TempDir
    lateinit var dir: Path

    private val started = CopyOnWriteArrayList<String>()
    private val helpers = object : PeerHelpers {
        override suspend fun start(name: String): Long? {
            started += name
            return null
        }
        override suspend fun stop(name: String) = Unit
        override fun reload(name: String) = Unit
        override fun running(name: String): RunningHelper? = null
    }

    /** One live chat on disk, and the name its peer has. */
    private fun chat(): String {
        val account = Files.createDirectories(
            dir.resolve("config/claude-splice/Claude-3p/local-agent-mode-sessions/01234567/89abcdef"),
        )
        Files.createDirectories(account.resolve("12345678/host-cwd"))
        Files.writeString(account.resolve("spaces.json"), """{"spaces":[{"id":"work","name":"Work"}]}""")
        val chat = Files.writeString(
            account.resolve("$SESSION.json"),
            """{"sessionId":"$SESSION","spaceId":"work","hostLoopMode":true,"isArchived":false}""",
        )
        val named = UUID.nameUUIDFromBytes("$chat:\"work\"".toByteArray()).toString().replace("-", "")
        return "dp-${named.take(SUFFIX_LENGTH)}"
    }

    @Test
    fun `a send to a chat whose peer name is held says so`() = testApplication {
        val peer = chat()
        val store = PeerStore(dir.resolve("settings"))
        val sender = store.register(PeerRequest("lead", dir.toString(), listOf("*")), emptySet())
        val key = Files.readString((sender as PeerRegistration.Registered).keyFile).trim()
        // What a register or revoke that was cut short leaves: the peer's folder, with no peer in it.
        Files.createDirectories(store.dir(peer))
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()
            override fun list(): SessionListing = SessionListing(read())
        }
        val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices(helpers) }, LogSink {})
        val env = mapOf("XDG_CONFIG_HOME" to dir.resolve("config").toString())
        val discovery = DesktopProjectChatDiscovery(EnvReader(env::get), LogSink {})
        val sending = PeerSendRoute(parts, PeerSendRate(), PeerLimits(store), ShareTailnetSends(parts), discovery)
        application {
            routing {
                post("/api/peers/self/send") { sending.send(call, checkNotNull(store.principal("Bearer $key"))) }
            }
        }

        val sent = client.post("/api/peers/self/send") { setBody("""{"to":"$peer","text":"Hello"}""") }

        assertEquals(HttpStatusCode.Conflict, sent.status, sent.bodyAsText())
        assertTrue("a peer named '$peer' already exists" in sent.bodyAsText(), sent.bodyAsText())
        assertEquals(emptyList<String>(), started.toList(), "a helper was started for a peer that is not registered")
    }
}
