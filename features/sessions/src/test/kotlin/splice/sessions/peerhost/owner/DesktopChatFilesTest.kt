// NEW: Dec 29, 2026: a Claude Desktop spaces.json whose `spaces` is not a list says nothing about the chats beside it.
// GET /api/peers keeps a chat it cannot judge, and a send still finds a chat of another account.
package splice.sessions.peerhost.owner

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerManagementRoutes
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerSendRoute
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ShareTailnetSends
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val SENDER = "lead"
private const val LISTED = """{"spaces":[{"id":"work","name":"Work"}]}"""
private const val SUFFIX_LENGTH = 28

class DesktopChatFilesTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { PeerStore(dir.resolve("settings")) }

    /** A Desktop account folder holding one chat of the space `work`, and [spaces] as its spaces.json. */
    private inner class Account(id: String, spaces: String) {
        private val folder: Path = Files.createDirectories(
            dir.resolve("config/claude-splice/Claude-3p/local-agent-mode-sessions/$id/89abcdef"),
        )
        val cwd: Path = Files.createDirectories(folder.resolve("12345678/host-cwd"))
        val peer: String

        init {
            Files.writeString(folder.resolve("spaces.json"), spaces)
            val session = "local_12345678-0000-0000-0000-000000000000"
            val chat = Files.writeString(
                folder.resolve("$session.json"),
                """{"sessionId":"$session","spaceId":"work","hostLoopMode":true,"isArchived":false}""",
            )
            val named = UUID.nameUUIDFromBytes("$chat:\"work\"".toByteArray()).toString().replace("-", "")
            peer = "dp-${named.take(SUFFIX_LENGTH)}"
        }
    }

    /** The list and send routes as the control server mounts them, the sends made as [SENDER]. */
    private suspend fun ApplicationTestBuilder.serve() {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()
            override fun list(): SessionListing = SessionListing(read())
        }
        val sender = store.register(PeerRequest(SENDER, dir.toString(), listOf("*")), emptySet())
        val key = Files.readString((sender as PeerRegistration.Registered).keyFile).trim()
        val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink {})
        val env = mapOf("XDG_CONFIG_HOME" to dir.resolve("config").toString())
        val limits = PeerLimits(store)
        val rate = PeerSendRate()
        val discovery = DesktopProjectChatDiscovery(EnvReader(env::get), LogSink {})
        val sending = PeerSendRoute(parts, rate, limits, ShareTailnetSends(parts), discovery)
        val manage = PeerManagementRoutes(parts, rate, limits, sending.rows)
        application {
            routing {
                get("/api/peers") { manage.list(call) }
                post("/api/peers/self/send") { sending.send(call, checkNotNull(store.principal("Bearer $key"))) }
            }
        }
    }

    @Test
    fun `a chat whose spaces cannot be read stays listed`() = testApplication {
        val unreadable = listOf("false", "{}", "[null]").mapIndexed { index, spaces ->
            Account("0123456$index", """{"spaces":$spaces}""")
        }
        unreadable.forEach { store.register(PeerRequest(it.peer, it.cwd.toString(), listOf("*")), emptySet()) }
        serve()

        val listing = client.get("/api/peers")

        assertEquals(HttpStatusCode.OK, listing.status, listing.bodyAsText())
        unreadable.forEach { assertNotNull(store.get(it.peer), "a chat it could not judge was revoked") }
    }

    @Test
    fun `a chat whose space is not among the listed ones is retired`() = testApplication {
        val removed = Account("01234567", """{"spaces":[]}""")
        store.register(PeerRequest(removed.peer, removed.cwd.toString(), listOf("*")), emptySet())
        serve()

        assertEquals(HttpStatusCode.OK, client.get("/api/peers").status)

        assertNull(store.get(removed.peer))
    }

    @Test
    fun `a send finds a chat beside an account whose spaces cannot be read`() = testApplication {
        Account("01234567", """{"spaces":{}}""")
        val chat = Account("76543210", LISTED)
        serve()

        val sent = client.post("/api/peers/self/send") { setBody("""{"to":"${chat.peer}","text":"Hello"}""") }

        assertNotNull(store.get(chat.peer), "the chat was not registered: ${sent.status} ${sent.bodyAsText()}")
    }
}
