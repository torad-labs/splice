// NEW: Dec 29, 2026 — the management routes of peers over a real store, mailbox and folder, mounted at the paths
// PeersMount gives them.
package splice.sessions.peercontrol

import io.ktor.http.HttpHeaders
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class PeerRouteRig(
    private val dir: Path,
    private val records: List<SessionRecord> = emptyList(),
    private val seatd: SeatdPeerBridge? = null,
    private val outbox: PeerOutbox? = null,
) {
    private val log = LogSink {}
    private val settings = dir.resolve("settings")
    private val state = dir.resolve("state")
    val store by lazy { PeerStore(settings) }

    /** Set before [serve]; null runs no helpers. */
    var helpers: PeerHelpers? = null

    private val parts by lazy {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = records

            override fun list(): SessionListing = SessionListing(records)
        }
        val services = PeerServices(helpers, PeerMailbox(store, state, log))
        PeerParts(store, registry, outbox, PeerServiceSource { services }, log, seatd = seatd)
    }

    private val sending by lazy {
        PeerSendRoute(parts, PeerSendRate(), PeerLimits(store), ShareTailnetSends(parts))
    }

    /** Peers registered 20 days ago with no mail since; call before [store] is read. */
    suspend fun quietPeers(vararg names: String) {
        val longAgo = Instant.now().minusMillis(TimeUnit.DAYS.toMillis(20))
        val before = PeerStore(settings, clock = Clock.fixed(longAgo, ZoneOffset.UTC))
        names.forEach { before.register(PeerRequest(it, dir.toString(), listOf("*")), emptySet()) }
    }

    suspend fun peer(name: String) {
        store.register(PeerRequest(name, dir.toString(), listOf("*")), emptySet())
    }

    fun journal(name: String): Path = state.resolve("peers/$name/journal.jsonl")

    /** An empty journal last written [at], as mail that came then leaves it. */
    fun mailTo(name: String, at: Instant = Instant.now()) {
        Files.createDirectories(journal(name).parent)
        Files.writeString(journal(name), "")
        Files.setLastModifiedTime(journal(name), FileTime.from(at))
    }

    fun routes(): PeerManagementRoutes = PeerManagementRoutes(parts, PeerSendRate(), PeerLimits(store), sending.rows)

    fun serve(app: ApplicationTestBuilder) {
        val manage = routes()
        val codex = PeerCodexRoutes(parts)
        val limit = PeerLimitRoute(parts, PeerLimits(store))
        app.application {
            routing {
                post("/api/peers/codex") { codex.attach(call) }
                get("/api/peers") { manage.list(call) }
                post("/api/peers/prune") { manage.prune(call) }
                post("/api/peers/self/send") {
                    val sender = checkNotNull(store.principal(call.request.headers[HttpHeaders.Authorization]))
                    sending.send(call, sender)
                }
                delete("/api/peers/{name}") { manage.revoke(call) }
                put("/api/peers/{name}/limit") { limit.set(call) }
            }
        }
    }
}
