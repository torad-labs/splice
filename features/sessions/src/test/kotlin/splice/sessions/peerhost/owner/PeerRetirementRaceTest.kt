// NEW: Dec 29, 2026: GET /api/peers retires peers whose Desktop chat or seatd seat is gone. A peer registered or moved
// under the same name between that look and the revoke stays, and a seatd that does not answer is asked once a sweep.
package splice.sessions.peerhost.owner

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerIoGuard
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerManagementRoutes
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ProcessSeatdCommandRunner
import splice.sessions.peercontrol.SeatdCommandRunner
import splice.sessions.peercontrol.SeatdExecResult
import splice.sessions.peercontrol.SeatdPeerBridge
import splice.sessions.peercontrol.ShareTailnetSends
import splice.sessions.peercontrol.TailnetPeerRows
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch

private const val PROJECT = "dp-203e2e15a50a311eab3d37f41735"
private const val NEW_SEAT_ONLY = """{"ok":true,"result":{"seats":[{"seat":"seat-new"}]}}"""

class PeerRetirementRaceTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { PeerStore(dir.resolve("settings")) }

    /** GET /api/peers as the control server mounts it; [swept] completes once the request waits or has answered. */
    private fun ApplicationTestBuilder.serve(
        seatd: SeatdPeerBridge? = null,
        swept: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()
            override fun list(): SessionListing = SessionListing(read())
        }
        val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink {}, seatd = seatd)
        val rows = TailnetPeerRows(parts, ShareTailnetSends(parts))
        val manage = PeerManagementRoutes(parts, PeerSendRate(), PeerLimits(store), rows)
        application {
            routing {
                get("/api/peers") {
                    coroutineScope {
                        launch(start = CoroutineStart.UNDISPATCHED) { manage.list(call) }
                        swept.complete(Unit)
                    }
                }
            }
        }
    }

    /** One listing whose sweep judged [name] before [change] and revokes it after: another register is mid-write, so
     *  [change] and then the sweep's revoke wait their turn behind it, in that order. */
    private suspend fun ApplicationTestBuilder.listedAcross(
        swept: CompletableDeferred<Unit>,
        change: PeerRequest,
    ) {
        val writing = CompletableDeferred<Unit>()
        val written = CountDownLatch(1)
        store.folder.ioGuard = PeerIoGuard { _, _ ->
            writing.complete(Unit)
            written.await()
        }
        coroutineScope {
            launch(Dispatchers.IO) { store.register(PeerRequest("other", dir.toString(), listOf("*")), emptySet()) }
            writing.await()
            launch(start = CoroutineStart.UNDISPATCHED) { store.register(change, emptySet()) }
            val listing = async { client.get("/api/peers") }
            swept.await()
            written.countDown()
            assertEquals(HttpStatusCode.OK, listing.await().status)
        }
    }

    @Test
    fun `a project chat registered at its new folder after the old one was judged gone stays`() = testApplication {
        val account = "local-agent-mode-sessions/aaaaaaaa/bbbbbbbb"
        val gone = Files.createDirectories(dir.resolve("old/$account/cccccccc/host-cwd"))
        val moved = Files.createDirectories(dir.resolve("moved"))
        val chat = PeerRequest(PROJECT, gone.toString(), listOf("*"))
        store.register(chat, emptySet())
        val swept = CompletableDeferred<Unit>()
        serve(swept = swept)

        listedAcross(swept, chat.copy(cwd = moved.toString()))

        assertEquals(moved.toString(), store.get(PROJECT)?.cwd, "the chat's new registration was revoked")
        assertEquals(moved.toString(), PeerStore(dir.resolve("settings")).get(PROJECT)?.cwd, "and its folder deleted")
    }

    @Test
    fun `a peer bound to a live seat after its old seat was judged gone stays`() = testApplication {
        val seated = PeerRequest("seated", dir.toString(), listOf("*"), label = PeerLabel(seat = "seat-old"))
        store.register(seated, emptySet())
        val swept = CompletableDeferred<Unit>()
        serve(SeatdPeerBridge(SeatdCommandRunner { _, _ -> SeatdExecResult(0, NEW_SEAT_ONLY, "") }), swept)

        listedAcross(swept, seated.copy(label = PeerLabel(seat = "seat-new")))

        assertEquals("seat-new", store.labels["seated"]?.seat, "the peer on the live seat was revoked")
    }

    @Test
    fun `a peer bound to a seat that started after the seats were listed stays`() = testApplication {
        val seated = PeerRequest("seated", dir.toString(), listOf("*"), label = PeerLabel(seat = "seat-old"))
        store.register(seated, emptySet())
        val listing = SeatdCommandRunner { _, _ ->
            store.register(seated.copy(label = PeerLabel(seat = "seat-later")), emptySet())
            SeatdExecResult(0, NEW_SEAT_ONLY, "")
        }
        serve(SeatdPeerBridge(listing))

        assertEquals(HttpStatusCode.OK, client.get("/api/peers").status)

        assertEquals("seat-later", store.labels["seated"]?.seat, "the listing is older than the seat it was judged by")
    }

    @Test
    fun `a chat and a seat that stay gone are still retired`() = testApplication {
        val gone = dir.resolve("local-agent-mode-sessions/aaaaaaaa/bbbbbbbb/cccccccc/host-cwd")
        store.register(PeerRequest(PROJECT, Files.createDirectories(gone).toString(), listOf("*")), emptySet())
        val seated = PeerRequest("seated", dir.toString(), listOf("*"), label = PeerLabel(seat = "seat-old"))
        store.register(seated, emptySet())
        serve(SeatdPeerBridge(SeatdCommandRunner { _, _ -> SeatdExecResult(0, NEW_SEAT_ONLY, "") }))

        assertEquals(HttpStatusCode.OK, client.get("/api/peers").status)
        assertEquals(emptyList<String>(), store.list().map { it.name })
    }

    @Test
    fun `a seatd that does not answer is not asked again for each peer bound to a seat`() = testApplication {
        val runs = dir.resolve("runs")
        val bin = Files.createDirectories(dir.resolve("bin"))
        for (program in listOf("seatd", "seatd-pipe")) {
            val file = Files.writeString(bin.resolve(program), "#!/bin/sh\necho \"$*\" >> '$runs'\nexit 1\n")
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        }
        val env = mapOf("PATH" to bin.toString(), "HOME" to dir.toString())
        serve(SeatdPeerBridge(ProcessSeatdCommandRunner(EnvReader(env::get))))
        for (name in listOf("one", "two", "three")) {
            store.register(PeerRequest(name, dir.toString(), listOf("*"), label = PeerLabel(seat = name)), emptySet())
        }

        val reply = client.get("/api/peers")

        assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        assertEquals(setOf("one", "two", "three"), store.list().map { it.name }.toSet(), "an unknown seat is not gone")
        val list = "list --by none --json"
        assertEquals(listOf(list, list), Files.readAllLines(runs), "the sweep looks once, and the listing once")
    }
}
