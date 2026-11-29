// The handover this whole package exists for, driven the way systemd drives it: a socket manager holds the listening
// socket, a daemon serves on it, that daemon goes away, and the next one serves on the same socket without a single
// connection being refused. The manager here is this test: it opens the listener and keeps it, exactly as PID 1 does.
package splice.http.listen

import io.ktor.server.application.call
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.epoll.Epoll
import io.netty.channel.epoll.EpollIoHandler
import io.netty.channel.epoll.EpollServerSocketChannel
import io.netty.channel.socket.SocketProtocolFamily
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import splice.core.memory.HeapBudget
import splice.http.ingress.HeapIngress
import splice.http.ingress.IngressErrorBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val CONTROL = "control"
private const val SERVER = "server"
private const val GRACE_MS = 100L
private const val TIMEOUT_MS = 15_000L
private const val QUIET_MS = 1_500

// why: the handover is systemd's and runs on epoll, so it exists on Linux alone. A Mac has neither, and refusing it
// there in words is ListenerInventoryTest's case.
@EnabledOnOs(OS.LINUX)
@Timeout(60)
class DescriptorAdoptionTest {

    @BeforeEach
    fun epollIsThere() {
        assertTrue(
            Epoll.isAvailable(),
            "the native transport must load, or adoption cannot be tested: ${Epoll.unavailabilityCause()}",
        )
    }

    /** The socket manager: a listening socket this test keeps, whose descriptor it hands over. */
    private class Manager(
        family: SocketProtocolFamily = SocketProtocolFamily.INET,
        bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    ) {
        private val loops = MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory())

        val channel: EpollServerSocketChannel = EpollServerSocketChannel(family).also { channel ->
            // AUTOREAD OFF, which is what makes this a manager and not a server: systemd holds the listening socket
            // and never accepts on it, so connections queue in the kernel until a daemon adopts the descriptor and
            // accepts them. A manager that accepts would answer nothing and swallow the very connection under test.
            channel.config().isAutoRead = false
            loops.register(channel).sync()
            channel.bind(InetSocketAddress(bindAddress, 0)).sync()
        }
        val fd: Int get() = channel.fd().intValue()
        val port: Int get() = (channel.localAddress() as InetSocketAddress).port

        fun close() {
            channel.close().sync()
            loops.shutdownGracefully()
        }
    }

    /** A handler held in flight: [entered] opens when it is reached, [release] lets it finish. */
    private data class Hold(val release: CountDownLatch, val entered: CountDownLatch)

    /** What a test adds to the served engine: a handler held in flight, and the ingress a head puts in front. */
    private data class Extras(val hold: Hold? = null, val ingress: HeapIngress? = null)

    private fun serve(
        port: Int,
        adopted: AdoptedListeners,
        body: String,
        bootstrap: AdoptedBootstrap = adopted.bootstrapFor(CONTROL),
        extras: Extras = Extras(),
    ): EmbeddedServer<*, *> {
        val hold = extras.hold
        val ingress = extras.ingress
        val server = embeddedServer(
            Netty,
            configure = {
                connector {
                    host = "127.0.0.1"
                    this.port = port
                }
                configureBootstrap = { bootstrap.applyTo(this) }
                ingress?.let { guard -> channelPipelineConfig = { pipeline -> guard.install(pipeline) } }
            },
        ) {
            ingress?.install(this)
            routing {
                get("/hi") { call.respondText(body) }
                get("/slow") {
                    hold?.entered?.countDown()
                    hold?.release?.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    call.respondText("slow-done")
                }
            }
        }
        server.start(wait = false)
        return server
    }

    private fun ready(fd: Int, port: Int): AdoptedListeners {
        val adoption = DescriptorAdoption().adopt(mapOf(CONTROL to fd), mapOf(CONTROL to port))
        return assertInstanceOf<Adoption.Ready>(adoption).listeners
    }

    private fun ask(port: Int): String = Socket().use { client ->
        client.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), TIMEOUT_MS.toInt())
        get(client)
    }

    private fun request(path: String): ByteArray =
        "GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray()

    private fun get(client: Socket, send: Boolean = true): String {
        client.soTimeout = TIMEOUT_MS.toInt()
        if (send) {
            client.getOutputStream().write(request("/hi"))
            client.getOutputStream().flush()
        }
        return client.getInputStream().readBytes().decodeToString()
    }

    @Test
    fun `a client that connects while no daemon is serving is answered by the next one`() {
        val manager = Manager()
        try {
            val adopted = ready(manager.fd, manager.port)
            val first = serve(manager.port, adopted, "first")
            assertTrue(ask(manager.port).endsWith("first"), "the adopted socket must serve before the gap")
            first.stop(GRACE_MS, TIMEOUT_MS)

            // THE GAP. Nothing is serving this port, and the connect must still be accepted: the manager holds the
            // listener, so the client waits in the kernel's accept queue instead of being refused.
            val waiting = Socket()
            waiting.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), manager.port), TIMEOUT_MS.toInt())
            val second = serve(manager.port, adopted, "second")
            waiting.use {
                val answer = get(it)
                assertTrue(answer.startsWith("HTTP/1.1 200"), "the connection opened in the gap was answered: $answer")
                assertTrue(answer.endsWith("second"), "and answered by the daemon that came up after it: $answer")
            }
            second.stop(GRACE_MS, TIMEOUT_MS)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `an engine stop leaves the manager's socket listening, so the same descriptor serves again`() {
        // A head restarted from the console is this case: within ONE process, the engine goes down and comes back. The
        // descriptor must survive, because the manager still holds the port and a second bind would be refused.
        val manager = Manager()
        try {
            val adopted = ready(manager.fd, manager.port)
            repeat(2) { round ->
                val engine = serve(manager.port, adopted, "round $round")
                assertTrue(ask(manager.port).endsWith("round $round"), "round $round must be served on the same socket")
                engine.stop(GRACE_MS, TIMEOUT_MS)
            }
            assertTrue(manager.channel.isActive, "the manager's own channel is untouched by the engines over it")
        } finally {
            manager.close()
        }
    }

    @Test
    fun `a draining engine stops accepting, finishes its turn, and the next engine answers the queued client`() {
        val manager = Manager()
        try {
            val adopted = ready(manager.fd, manager.port)
            val bootstrap = adopted.bootstrapFor(CONTROL)
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val draining = serve(manager.port, adopted, "draining", bootstrap, Extras(Hold(release, entered)))

            // A turn in flight when the drain starts: connected and asking before accepting stops.
            val inFlight = Socket()
            inFlight.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), manager.port), TIMEOUT_MS.toInt())
            inFlight.getOutputStream().write(request("/slow"))
            inFlight.getOutputStream().flush()
            assertTrue(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the in-flight turn reached the handler")

            bootstrap.pauseAccepting()

            // A request queued at the start of a long drain: the kernel completes the connect, nobody accepts it.
            val queued = Socket()
            queued.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), manager.port), TIMEOUT_MS.toInt())
            queued.getOutputStream().write(request("/hi"))
            queued.getOutputStream().flush()
            queued.soTimeout = QUIET_MS
            assertThrows<SocketTimeoutException>("a paused engine must not answer a new connection") {
                queued.getInputStream().read()
            }

            // The drain finishes the turn it holds, whole, on the connection it already had.
            release.countDown()
            inFlight.use { assertTrue(get(it, send = false).endsWith("slow-done"), "the in-flight turn must finish") }

            // Stopping a paused engine closes its channel a second time; that must not fail, and the descriptor must
            // stay listening for the daemon that comes next, which answers the connection that waited the whole time.
            draining.stop(GRACE_MS, TIMEOUT_MS)
            assertTrue(manager.channel.isActive, "the manager's socket outlives the paused engine")
            val next = serve(manager.port, adopted, "next")
            queued.use {
                it.soTimeout = TIMEOUT_MS.toInt()
                val answer = it.getInputStream().readBytes().decodeToString()
                assertTrue(answer.startsWith("HTTP/1.1 200"), "the queued request was answered, not reset: $answer")
                assertTrue(answer.endsWith("next"), "and answered by the engine that came up after the drain: $answer")
            }
            next.stop(GRACE_MS, TIMEOUT_MS)
        } finally {
            manager.close()
        }
    }

    /** A daemon the way a head is built: the heap-charged ingress in front of the engine, so its connections are the
     *  ones the drain closes. */
    private fun guarded() = HeapIngress(
        HeapBudget(heapLimitBytes = Long.MAX_VALUE, budgetBytes = 64L * 1024 * 1024),
        { 1024 * 1024 },
        IngressErrorBody { type, why -> "{\"type\":\"$type\",\"message\":\"$why\"}" },
    )

    /** A connection that sent one request without asking to close, was answered, and is now open and idle. */
    private fun keptOpenAfterOneRequest(port: Int): Socket {
        val kept = Socket()
        kept.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), TIMEOUT_MS.toInt())
        kept.soTimeout = TIMEOUT_MS.toInt()
        kept.getOutputStream().write("GET /hi HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
        kept.getOutputStream().flush()
        val first = ByteArray(1024).let { buffer -> String(buffer, 0, kept.getInputStream().read(buffer)) }
        assertTrue(
            first.startsWith("HTTP/1.1 200") && first.endsWith("draining"),
            "the first request is served: $first",
        )
        return kept
    }

    @Test
    fun `an idle kept-open connection is closed at drain start, so its next request waits for the next daemon`() {
        val manager = Manager()
        try {
            val adopted = ready(manager.fd, manager.port)
            val bootstrap = adopted.bootstrapFor(CONTROL)
            val ingress = guarded()
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val draining = serve(manager.port, adopted, "draining", bootstrap, Extras(Hold(release, entered), ingress))

            // A keep-alive client that already asked once: its connection stays open, idle, the way Claude Code's does.
            val kept = keptOpenAfterOneRequest(manager.port)

            // A turn in flight on another connection, which the drain must not touch.
            val inFlight = Socket()
            inFlight.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), manager.port), TIMEOUT_MS.toInt())
            inFlight.getOutputStream().write(request("/slow"))
            inFlight.getOutputStream().flush()
            assertTrue(entered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the in-flight turn reached the handler")

            // The start of the drain, as the head does it: stop accepting, then close what is idle.
            bootstrap.pauseAccepting()
            ingress.closeIdleConnections()

            assertEquals(
                -1,
                kept.getInputStream().read(),
                "the idle kept-open connection is closed, never left to be refused",
            )
            release.countDown()
            inFlight.use {
                assertTrue(get(it, send = false).endsWith("slow-done"), "the turn in flight finishes whole")
            }

            // The client's next request opens a new connection, waits in the kernel, and the next daemon answers it.
            val retried = Socket()
            retried.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), manager.port), TIMEOUT_MS.toInt())
            retried.getOutputStream().write(request("/hi"))
            retried.getOutputStream().flush()
            draining.stop(GRACE_MS, TIMEOUT_MS)
            val next = serve(manager.port, adopted, "next")
            retried.use {
                it.soTimeout = TIMEOUT_MS.toInt()
                val answer = it.getInputStream().readBytes().decodeToString()
                assertTrue(
                    answer.startsWith("HTTP/1.1 200") && answer.endsWith("next"),
                    "answered by the next daemon, not refused: $answer",
                )
            }
            next.stop(GRACE_MS, TIMEOUT_MS)
        } finally {
            manager.close()
        }
    }

    // Splice lays its sockets from splice.toml at each `splice restart`, so a head whose port changed between two
    // restarts can still be handed its old port after a crash or a reboot. That daemon boots: the stale socket stays
    // with systemd, and the listener binds the port splice.toml names now.
    @Test
    fun `a socket on a port splice toml no longer names is left out, so its listener binds its own port`() {
        val manager = Manager()
        try {
            val moved = DescriptorAdoption().adopt(mapOf(CONTROL to manager.fd), mapOf(CONTROL to manager.port + 1))

            val ready = assertInstanceOf<Adoption.Ready>(moved)
            assertFalse(ready.listeners.has(CONTROL), "the stale socket would serve the listener on its old port")
            assertTrue(ready.left.single().startsWith("wrong_endpoint"), "the stale socket is not named: ${ready.left}")
        } finally {
            manager.close()
        }
    }

    @Test
    fun `a hand-off that is not a listening loopback socket is refused, with the reason`() {
        val manager = Manager()
        try {
            // Descriptor 0 is this JVM's stdin: a real descriptor, not a socket, which is the shape a manager that
            // passed the wrong thing produces.
            val notASocket = DescriptorAdoption().adopt(mapOf(CONTROL to 0), mapOf(CONTROL to 1))
            assertTrue(assertInstanceOf<Adoption.Refused>(notASocket).reasons.single().startsWith("malformed"))
        } finally {
            manager.close()
        }
    }

    @Test
    fun `server listener adopts non-loopback IPv4 and IPv6 sockets while control still refuses them`() {
        val wildcardV4 = Manager(SocketProtocolFamily.INET, InetAddress.getByName("0.0.0.0"))
        val wildcardV6 = Manager(SocketProtocolFamily.INET6, InetAddress.getByName("::"))
        try {
            // Control still refuses non-loopback sockets (both 0.0.0.0 and ::).
            val refusedV4 = DescriptorAdoption().adopt(
                mapOf(CONTROL to wildcardV4.fd),
                mapOf(CONTROL to wildcardV4.port),
            )
            assertTrue(assertInstanceOf<Adoption.Refused>(refusedV4).reasons.single().startsWith("wrong_endpoint"))
            val refusedV6 = DescriptorAdoption().adopt(
                mapOf(CONTROL to wildcardV6.fd),
                mapOf(CONTROL to wildcardV6.port),
            )
            assertTrue(assertInstanceOf<Adoption.Refused>(refusedV6).reasons.single().startsWith("wrong_endpoint"))

            // Server adopts 0.0.0.0 and serves real HTTP on it.
            val adoptedV4 = assertInstanceOf<Adoption.Ready>(
                DescriptorAdoption().adoptEndpoints(
                    mapOf(SERVER to wildcardV4.fd),
                    mapOf(SERVER to ExpectedEndpoint(wildcardV4.port, "0.0.0.0", allowNonLoopback = true)),
                ),
            ).listeners
            val engineV4 = serve(wildcardV4.port, adoptedV4, "team-v4", adoptedV4.bootstrapFor(SERVER))
            try {
                assertTrue(ask(wildcardV4.port).endsWith("team-v4"))
            } finally {
                engineV4.stop(GRACE_MS, TIMEOUT_MS)
            }

            // Server adopts dual-stack [::] both for "::" and for "0.0.0.0" and serves real HTTP on it.
            val adoptedV6 = assertInstanceOf<Adoption.Ready>(
                DescriptorAdoption().adoptEndpoints(
                    mapOf(SERVER to wildcardV6.fd),
                    mapOf(SERVER to ExpectedEndpoint(wildcardV6.port, "0.0.0.0", allowNonLoopback = true)),
                ),
            ).listeners
            val engineV6 = serve(wildcardV6.port, adoptedV6, "team-v6", adoptedV6.bootstrapFor(SERVER))
            try {
                assertTrue(ask(wildcardV6.port).endsWith("team-v6"))
            } finally {
                engineV6.stop(GRACE_MS, TIMEOUT_MS)
            }
        } finally {
            wildcardV4.close()
            wildcardV6.close()
        }
    }
}
