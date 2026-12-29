// Regression test for socket-activated Team Server Mode live restarts: restarting (or stopping and starting) the
// team server through DaemonServer.startLive on the same listen address must reuse the inherited socket-activated
// descriptor rather than trying to self-bind and taking the listener offline.
package splice.app.server

import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.epoll.Epoll
import io.netty.channel.epoll.EpollIoHandler
import io.netty.channel.epoll.EpollServerSocketChannel
import io.netty.channel.socket.SocketProtocolFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedTurnBoard
import splice.core.testing.TestPorts
import splice.core.topology.ServerConfig
import splice.core.topology.ServerLimits
import splice.core.topology.ServerProbe
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.http.listen.AdoptedListeners
import splice.http.listen.Adoption
import splice.http.listen.DescriptorAdoption
import splice.http.listen.ExpectedEndpoint
import splice.server.pool.UpstreamPools
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

@EnabledOnOs(OS.LINUX)
@Timeout(60)
internal class DaemonServerRestartTest {
    @TempDir
    lateinit var state: Path

    private fun openManager(): Pair<MultiThreadIoEventLoopGroup, EpollServerSocketChannel> {
        val loops = MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory())
        val channel = EpollServerSocketChannel(SocketProtocolFamily.INET).apply {
            config().isAutoRead = false
            loops.register(this).sync()
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)).sync()
            deregister().sync()
        }
        return loops to channel
    }

    private fun adoptServer(channel: EpollServerSocketChannel): Pair<Int, AdoptedListeners> {
        val port = (channel.localAddress() as InetSocketAddress).port
        val fd = channel.fd().intValue()
        val adopted = assertInstanceOf(
            Adoption.Ready::class.java,
            DescriptorAdoption().adoptEndpoints(
                mapOf("server" to fd),
                mapOf("server" to ExpectedEndpoint(port, "127.0.0.1", allowNonLoopback = true)),
            ),
        ).listeners
        return port to adopted
    }

    private fun health(http: HttpClient, port: Int): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/health")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun buildServer(initial: Topology, scope: CoroutineScope): DaemonServer {
        val log = LogSink { }
        val paths = StatePaths(baseOverride = state)
        return DaemonServer(
            topology = initial,
            config = ConfigService(paths),
            turnKey = TurnKey(MgmtKey(paths)),
            log = log,
            stateDir = state,
            configDir = state,
            pools = UpstreamPools(scope, log),
        )
    }

    /** The pools and their checks are made once, as the daemon boots; their caps change under a live start. */
    @Test
    fun `a live start says a changed probe waits for a restart, and a changed cap does not`() {
        val port = TestPorts.reserve()
        val booted = ServerConfig(listen = "127.0.0.1:$port", commands = listOf("claude-team"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = buildServer(Topology(server = booted), scope)
        try {
            server.open(emptyMap(), ServedTurnBoard())
            val capped = booted.copy(limits = ServerLimits(inflightPerUpstream = 2))
            val cap = runBlocking { server.startLive(Topology(server = capped)) }
            assertTrue(cap.started && !cap.restartRequired, "${cap.reason}")
            assertNull(cap.reason)

            val probed = capped.copy(probe = ServerProbe(everySeconds = 5))
            val probe = runBlocking { server.startLive(Topology(server = probed)) }
            assertTrue(probe.started && probe.restartRequired, "${probe.reason}")
            assertTrue(probe.reason.orEmpty().contains("[server.probe]"), "${probe.reason}")
        } finally {
            runBlocking { server.close(drain = false) }
            scope.cancel()
        }
    }

    @Test
    fun `a live start that cannot serve leaves the server that was running serving`() {
        val port = TestPorts.reserve()
        val booted = ServerConfig(listen = "127.0.0.1:$port", commands = listOf("claude-team"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = buildServer(Topology(server = booted), scope)
        val http = HttpClient.newHttpClient()
        try {
            server.open(emptyMap(), ServedTurnBoard())
            assertEquals(200, health(http, port).statusCode())
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { other ->
                val taken = booted.copy(listen = "127.0.0.1:${other.localPort}")
                val noPort = runBlocking { server.startLive(Topology(server = taken)) }
                assertTrue(!noPort.started && noPort.running, "${noPort.reason}")
                assertTrue(noPort.reason.orEmpty().contains("127.0.0.1:$port goes on serving"), "${noPort.reason}")
                assertEquals(200, health(http, port).statusCode(), "the running server was not closed")
            }

            val noCert = booted.copy(tlsCert = "missing.pem", tlsKey = "missing.key")
            val badTls = runBlocking { server.startLive(Topology(server = noCert)) }
            assertTrue(!badTls.started && badTls.running, "${badTls.reason}")
            assertTrue(badTls.reason.orEmpty().contains("serves again as before"), "${badTls.reason}")
            assertEquals(200, health(http, port).statusCode(), "the server that ran is back on its port")
            assertEquals(booted, server.configuredTopology().server)
        } finally {
            http.close()
            runBlocking { server.close(drain = false) }
            scope.cancel()
        }
    }

    @Test
    fun `startLive and stopLive preserve a socket-activated listener on the same address`() {
        assertTrue(Epoll.isAvailable(), "epoll unavailable: ${Epoll.unavailabilityCause()}")
        val (loops, channel) = openManager()
        val (port, adopted) = adoptServer(channel)
        val initial = Topology(
            server = ServerConfig(listen = "127.0.0.1:$port", commands = listOf("claude-team"), drainSeconds = 5),
        )
        val updated = Topology(
            server = ServerConfig(listen = "127.0.0.1:$port", commands = listOf("claude-team"), drainSeconds = 10),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = buildServer(initial, scope)
        val http = HttpClient.newHttpClient()
        try {
            server.open(emptyMap(), ServedTurnBoard(), adopted = adopted.bootstrapFor("server"))
            assertEquals(200, health(http, port).statusCode())
            assertTrue(channel.isActive, "manager socket must stay active after initial open")

            val restarted = runBlocking { server.startLive(updated) }
            assertTrue(restarted.started && restarted.running, "live restart failed: ${restarted.reason}")
            assertNull(restarted.reason)
            assertEquals(200, health(http, port).statusCode(), "adopted listener must keep serving after restart")
            assertTrue(channel.isActive, "manager socket must stay active after live restart")

            assertFalse(runBlocking { server.stopLive() }.running, "stopLive must stop the running server")
            assertTrue(channel.isActive, "manager socket must survive stopLive")

            val resumed = runBlocking { server.startLive(updated) }
            assertTrue(resumed.started && resumed.running, "re-starting after stopLive failed: ${resumed.reason}")
            assertNull(resumed.reason)
            assertEquals(200, health(http, port).statusCode(), "adopted listener must answer again after stop/start")
        } finally {
            http.close()
            runBlocking { server.close(drain = false) }
            scope.cancel()
            channel.close().sync()
            loops.shutdownGracefully()
        }
    }
}
