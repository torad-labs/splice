package splice.app.cli.peer

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import splice.app.control.peer.PeerParts
import splice.app.control.peer.PeerRegisterRoute
import splice.app.control.peer.PeerServiceSource
import splice.app.control.peer.PeerServices
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import java.nio.file.Path

internal class DesktopPeerAttachServer(dir: Path, store: PeerStore) : AutoCloseable {
    private val registry = SessionRegistry(dir.resolve("sessions"), RouteOfPid { error("no sessions") })
    private val parts = PeerParts(store, registry, null, PeerServiceSource { PeerServices() }, LogSink {})
    private val route = PeerRegisterRoute(parts)
    private val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        routing { post("/api/peers") { route.register(call) } }
    }.start(wait = false)

    val port: Int = runBlocking { server.engine.resolvedConnectors().single().port }

    override fun close() {
        server.stop(0, 0)
    }
}
