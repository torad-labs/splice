// A send to a peer that serves its own inbox finds the owner's registration, then looks at the registry again for who
// is on that socket. Between the two looks the owner can end and another session can take the socket over: the message
// is then refused, and nothing is written to the session that is there now.
package splice.sessions.note

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOwnerProcesses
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
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionSource
import splice.sessions.registry.SessionStatus
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val SEND = "/api/peers/self/send"

/** The registry as [first] at one look, and as [then] at every look after it. */
private class ChangingRegistry(
    private val first: List<SessionRecord>,
    private val then: List<SessionRecord>,
) : SessionSource {
    private var looked = false

    override fun read(): List<SessionRecord> = if (looked) then else first.also { looked = true }

    override fun list(): SessionListing = SessionListing(read())
}

/** The sender's helper, which only has to be running. */
private class SenderHelper(private val socket: Path) : PeerHelpers {
    override suspend fun start(name: String): Long? = null

    override suspend fun stop(name: String) = Unit

    override fun reload(name: String) = Unit

    override fun running(name: String): RunningHelper = RunningHelper(1, socket.toString())
}

class PeerTargetRecheckTest {
    @TempDir
    lateinit var dir: Path

    private val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
    private val store by lazy { PeerStore(dir.resolve("settings")) }
    private val inbox by lazy { dir.resolve("cc/1.sock") }

    /** The inbox both sessions name, listening for the whole test; an accept answers at once, with null for nobody. */
    private val listening by lazy {
        val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createDirectory(dir.resolve("cc"), ownerOnly)
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(inbox))
            configureBlocking(false)
            Files.setPosixFilePermissions(inbox, PosixFilePermissions.fromString("rw-------"))
        }
    }

    @AfterEach
    fun close() = listening.close()

    private fun session(id: String, pid: Long, procStart: String?) = SessionRecord(
        sessionId = id,
        name = null,
        status = SessionStatus("idle"),
        route = SessionRoute.Unknown,
        availability = SessionAvailability.LIVE,
        process = SessionProcess(pid, dir.toString(), 1, 1, inbox.toString(), procStart = procStart),
        client = SessionClient("claude-code", "2.1.305", peerProtocol = 1),
    )

    private val owners get() = session("owners-session", owner.pid, owner.procStart)

    /** The send as the control server mounts it, from the peer `gary` to `harbor`, whose owner serves its own inbox. */
    private suspend fun ApplicationTestBuilder.send(registry: SessionSource): HttpResponse {
        listening
        val requests = listOf(
            PeerRequest("gary", dir.toString(), listOf("*")),
            PeerRequest("harbor", dir.toString(), listOf("*"), owner, nativeInbox = true),
        )
        requests.forEach { assertInstanceOf(PeerRegistration.Registered::class.java, store.register(it, emptySet())) }
        val services = PeerServices(helpers = SenderHelper(dir.resolve("cc/2.sock")))
        val outbox = PeerNoteSocket(Dispatchers.IO)
        val parts = PeerParts(store, registry, outbox, PeerServiceSource { services }, LogSink {})
        val route = PeerSendRoute(parts, PeerSendRate(), PeerLimits(store), ShareTailnetSends(parts))
        application {
            routing {
                post(SEND) {
                    route.send(call, checkNotNull(store.principal(call.request.headers[HttpHeaders.Authorization])))
                }
            }
        }
        return client.post(SEND) {
            header(HttpHeaders.Authorization, "Bearer ${Files.readString(store.keyFile("gary")).trim()}")
            setBody("""{"to": "harbor", "text": "for the owner only"}""")
        }
    }

    @Test
    fun `a message to a peer whose socket another session took over is refused and that session gets nothing`() =
        testApplication {
            val parent = ProcessHandle.current().parent().orElseThrow().pid()
            val replacement = session("another-session", parent, "1")

            val reply = send(ChangingRegistry(listOf(owners), listOf(replacement)))

            assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
            assertNull(listening.accept(), "the session on the socket now was sent another session's message")
        }

    @Test
    fun `a message to a peer whose owner began another session in between is refused`() = testApplication {
        val reply = send(ChangingRegistry(listOf(owners), listOf(owners.copy(sessionId = "its-next-session"))))

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertNull(listening.accept())
    }

    @Test
    fun `a message to a peer whose registration went in between is refused`() = testApplication {
        val reply = send(ChangingRegistry(listOf(owners), emptyList()))

        assertEquals(HttpStatusCode.Conflict, reply.status, reply.bodyAsText())
        assertNull(listening.accept())
    }

    @Test
    fun `a message to a peer that is still there arrives, also when its registration was refreshed in between`() =
        testApplication {
            val refreshed = owners.copy(process = owners.process.copy(updatedAt = 2))

            val reply = send(ChangingRegistry(listOf(owners), listOf(refreshed)))

            assertEquals(HttpStatusCode.Accepted, reply.status, reply.bodyAsText())
            val received = checkNotNull(listening.accept()).use {
                Channels.newInputStream(it).readBytes().toString(Charsets.UTF_8)
            }
            assertTrue("for the owner only" in received, received)
        }
}
