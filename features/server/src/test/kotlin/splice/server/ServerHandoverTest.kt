// Zero-cut handover on the team server listener (#885): a socket manager holds the non-loopback `server` socket, the
// first ServerMode adopts it and begins a long turn, retires (pausing accepting and closing idle connections), and the
// second ServerMode adopts the same socket and answers new turns immediately while the first finishes its turn whole.
package splice.server

import com.sun.net.httpserver.HttpServer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.epoll.Epoll
import io.netty.channel.epoll.EpollIoHandler
import io.netty.channel.epoll.EpollServerSocketChannel
import io.netty.channel.socket.SocketProtocolFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.core.server.ServedTurnBoard
import splice.core.server.SharedHead
import splice.core.server.SharedHeads
import splice.core.topology.ServerAddress
import splice.core.topology.ServerConfig
import splice.core.topology.ServerLimits
import splice.core.util.LogSink
import splice.http.listen.AdoptedListeners
import splice.http.listen.Adoption
import splice.http.listen.DescriptorAdoption
import splice.http.listen.ExpectedEndpoint
import splice.server.profile.ServerMode
import splice.server.profile.ServerReach
import splice.server.profile.ServerRelay
import splice.server.routes.ServerAnswer
import splice.share.relay.AuthenticatedRelay
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.io.BufferedReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private const val OLD_STREAM_TAIL = "event: content_block_delta\ndata: {\"text\":\"finished-on-old\"}\n\n" +
    "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"

@EnabledOnOs(OS.LINUX)
@Timeout(60)
internal class ServerHandoverTest {
    @TempDir
    lateinit var state: Path

    private val workers = Executors.newCachedThreadPool()
    private val release = CountDownLatch(1)
    private val held = Semaphore(0)

    private val head = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        createContext("/v1/messages") { exchange ->
            val asked = exchange.requestBody.use { it.readBytes() }.decodeToString()
            if ("hold-me" in asked) {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { wire ->
                    wire.write("event: message_start\ndata: {\"type\":\"message_start\"}\n\n".toByteArray())
                    wire.flush()
                    held.release()
                    release.await()
                    wire.write(OLD_STREAM_TAIL.toByteArray())
                }
                return@createContext
            }
            val body = """{"type":"message","content":[{"type":"text","text":"answered-on-new"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        head.stop(0)
        workers.shutdownNow()
    }

    private fun openManager(): Pair<MultiThreadIoEventLoopGroup, EpollServerSocketChannel> {
        val loops = MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory())
        val channel = EpollServerSocketChannel(SocketProtocolFamily.INET).apply {
            config().isAutoRead = false
            loops.register(this).sync()
            bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0)).sync()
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
                mapOf("server" to ExpectedEndpoint(port, "0.0.0.0", allowNonLoopback = true)),
            ),
        ).listeners
        return port to adopted
    }

    private fun turnRequest(port: Int, key: String, content: String): HttpRequest {
        val stream = content == "hold-me"
        val body = """{"model":"m","max_tokens":8,"stream":$stream,"messages":[{"role":"user","content":"$content"}]}"""
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/door/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
    }

    private fun connectDuringTransfer(port: Int, key: String): Socket = Socket("127.0.0.1", port).apply {
        soTimeout = 10_000
        val body = """{"model":"m","messages":[{"role":"user","content":"fresh"}]}"""
        val request = "POST /door/v1/messages HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
            "x-api-key: $key\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n" +
            "Connection: close\r\n\r\n$body"
        getOutputStream().write(request.toByteArray())
    }

    private fun openIdleKeepAlive(port: Int): Socket = Socket("127.0.0.1", port).apply {
        soTimeout = 10_000
        getOutputStream().write("GET /health HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
        getOutputStream().flush()
        // The whole answer is read, headers and body: a byte of it left unread would be read later as the connection
        // still being open.
        val answer = getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = answer.read()
            check(next >= 0) { "the health answer ended inside its headers: $head" }
            head.append(next.toChar())
        }
        assertTrue(head.startsWith("HTTP/1.1 200"), head.toString())
        val length = checkNotNull(Regex("(?i)\r\ncontent-length: (\\d+)\r\n").find(head)) { "no Content-Length: $head" }
        val body = length.groupValues[1].toInt()
        assertEquals(body, answer.readNBytes(body).size, "the health answer ended inside its body")
    }

    /** A key for ada, minted by [mode]. */
    private fun adaKey(mode: ServerMode): String {
        val created = runBlocking { mode.keyApi.create(buildJsonObject { put("person", "ada@team.example") }) }
        return assertInstanceOf(ServerAnswer.Done::class.java, created).body.getValue("key").jsonPrimitive.content
    }

    /** A streamed turn with [key] that the stand-in head holds: it reached the head, and its client has a 200 and the
     *  event that starts the message. The open reader comes back, for the rest once the head is let go on. */
    private fun heldTurn(port: Int, key: String): BufferedReader {
        val inFlight = HttpClient.newHttpClient()
            .sendAsync(turnRequest(port, key, "hold-me"), HttpResponse.BodyHandlers.ofInputStream())
        assertTrue(held.tryAcquire(1, 10, TimeUnit.SECONDS), "in-flight turn never reached stand-in head")
        val oldAnswer = inFlight.get(10, TimeUnit.SECONDS)
        assertEquals(200, oldAnswer.statusCode())
        val stream = oldAnswer.body().bufferedReader()
        assertEquals("event: message_start", stream.readLine())
        return stream
    }

    /** [oldMode] finishes while the head is let go on, and the held turn ends on it whole: the rest of [stream]. */
    private fun finishedOnOld(oldMode: ServerMode, stream: BufferedReader): String {
        val finishing = CompletableFuture.runAsync({ runBlocking { oldMode.finish(30_000L) } }, workers)
        release.countDown()
        val oldTail = stream.use { it.readText() }
        assertTrue("finished-on-old" in oldTail, oldTail)
        finishing.get(10, TimeUnit.SECONDS)
        return oldTail
    }

    /** Closes the successor when there is one, then the old mode, then the manager's socket and its loops. */
    private fun closeAll(
        newMode: ServerMode?,
        oldMode: ServerMode,
        channel: EpollServerSocketChannel,
        loops: MultiThreadIoEventLoopGroup,
    ) {
        runBlocking {
            newMode?.close(drain = false)
            oldMode.close(drain = false)
        }
        channel.close().sync()
        loops.shutdownGracefully()
    }

    private fun assertFeedDisconnects(port: Int, key: String, retire: () -> Unit) {
        HttpClient.newHttpClient().use { events ->
            openRevocationFeed(events, port, key).use { feed ->
                retire()
                assertNull(feed.readLine(), "a retiring worker must disconnect subscribers before the successor")
            }
        }
    }

    private fun openRevocationFeed(http: HttpClient, port: Int, key: String): BufferedReader {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/server/keys/events"))
            .header("x-api-key", key)
            .build()
        val events = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        assertEquals(200, events.statusCode())
        return events.body().bufferedReader().also { stream ->
            assertEquals("event: resync", stream.readLine())
            assertEquals("data: {}", stream.readLine())
            assertEquals("", stream.readLine())
        }
    }

    private fun openMode(config: ServerConfig, port: Int, adopted: AdoptedListeners): ServerMode {
        val machine = object : SharedHeads {
            override val machine: String = "gpu-box"
            override fun offered(): List<SharedHead> = listOf(StandInHead(head.address.port))
        }
        val key = TurnKey(MgmtKey(StatePaths(baseOverride = state)))
        val reach = ServerReach(
            ServerRelay(AuthenticatedRelay(key)::open),
            ServedTurnBoard(),
            gateway = StandInDoor(machine.offered()),
            adopted = adopted.bootstrapFor("server"),
        )
        return ServerMode(config, state.resolve("server"), Dispatchers.IO, LogSink { }).also {
            it.open(ServerAddress("0.0.0.0", port), machine, reach, state)
        }
    }

    private fun assertWritesRetired(mode: ServerMode) = runBlocking {
        val person = mode.personApi.set("ada@team.example", buildJsonObject { put("inflight", 4) })
        val teamChange = buildJsonObject { putJsonArray("commands") { add(JsonPrimitive("claude-team")) } }
        val team = mode.teamApi.set("core", teamChange)
        val budgetChange = buildJsonObject {
            put("scope", "person")
            put("name", "ada@team.example")
            put("daily_usd", 1)
        }
        val budget = mode.books.budgetApi.set(budgetChange)
        for (answer in listOf(person, team, budget)) {
            assertEquals(503, assertInstanceOf(ServerAnswer.Refused::class.java, answer).status.value)
        }
    }

    private fun retireChecked(mode: ServerMode, adopted: AdoptedListeners) {
        val stillServing = assertThrows(IllegalStateException::class.java, adopted::requireDetached)
        assertTrue(stillServing.message.orEmpty().contains("server"))
        assertTrue(runBlocking { mode.retire() }, "adopted server listener must retire without blocking")
        adopted.requireDetached()
        assertWritesRetired(mode)
    }

    @Test
    fun `container handover closes the revocation feed and keeps the in-flight turn whole`() = handOver(checked = true)

    @Test
    fun `handover enforces inflight_total across retiring predecessor and active successor`() {
        assertTrue(Epoll.isAvailable(), "epoll unavailable: ${Epoll.unavailabilityCause()}")
        val (loops, channel) = openManager()
        val (port, adopted) = adoptServer(channel)
        val config = config(port).copy(limits = ServerLimits(inflightTotal = 1))
        val oldMode = openMode(config, port, adopted)
        var newMode: ServerMode? = null
        try {
            val key = adaKey(oldMode)
            val stream = heldTurn(port, key)

            assertTrue(runBlocking { oldMode.retire() })
            newMode = openMode(config, port, adopted)

            val overCap = HttpClient.newHttpClient()
                .send(turnRequest(port, key, "over-cap"), HttpResponse.BodyHandlers.ofString())
            assertEquals(
                429,
                overCap.statusCode(),
                "successor exceeded inflight_total during handover: ${overCap.body()}",
            )
            assertTrue("inflight_total = 1" in overCap.body(), overCap.body())

            finishedOnOld(oldMode, stream)

            val afterDrain = HttpClient.newHttpClient()
                .send(turnRequest(port, key, "after-drain"), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, afterDrain.statusCode(), afterDrain.body())
        } finally {
            closeAll(newMode, oldMode, channel, loops)
        }
    }

    private fun config(port: Int): ServerConfig = ServerConfig(
        listen = "0.0.0.0:$port",
        commands = listOf("claude-team"),
        drainSeconds = 300,
        admins = listOf("ada@team.example"),
        adminCidrs = listOf("127.0.0.1"),
    )

    private fun handOver(checked: Boolean) {
        assertTrue(Epoll.isAvailable(), "epoll unavailable: ${Epoll.unavailabilityCause()}")
        val (loops, channel) = openManager()
        val (port, adopted) = adoptServer(channel)
        val config = config(port)
        val retiring = if (checked) adopted.withCheckedRetirement() else adopted
        val oldMode = openMode(config, port, retiring)
        var newMode: ServerMode? = null
        try {
            val key = adaKey(oldMode)
            val idle = openIdleKeepAlive(port)
            val stream = heldTurn(port, key)

            assertFeedDisconnects(port, key) {
                if (checked) retireChecked(oldMode, retiring) else assertTrue(runBlocking { oldMode.retire() })
            }
            idle.use { assertEquals(-1, it.getInputStream().read(), "idle keep-alive connection must close on retire") }

            connectDuringTransfer(port, key).use { queued ->
                newMode = openMode(config, port, adopted)
                val fresh = queued.getInputStream().readAllBytes().decodeToString()
                assertTrue(fresh.startsWith("HTTP/1.1 200"), fresh)
                assertTrue("answered-on-new" in fresh, fresh)
            }

            val oldTail = finishedOnOld(oldMode, stream)
            assertTrue(oldTail.endsWith("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"), oldTail)

            assertTrue(channel.isActive, "manager's server socket must survive old daemon finish")
            val afterFinish = HttpClient.newHttpClient()
                .send(turnRequest(port, key, "after"), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, afterFinish.statusCode(), afterFinish.body())
        } finally {
            closeAll(newMode, oldMode, channel, loops)
        }
    }
}
