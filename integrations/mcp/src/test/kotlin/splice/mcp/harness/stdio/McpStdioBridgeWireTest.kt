package splice.mcp.harness.stdio

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PipedReader
import java.io.PipedWriter
import java.io.Reader
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""
private const val CALL = """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{}}"""
private const val EVENTS = "text/event-stream"
private const val JSON = "application/json"

// why: far past the bounded wait a bridge gives a server once its client has gone, and short of a hung run.
private const val BACKSTOP_S = 30L

// why: a writer nobody holds back finishes the whole flood well inside this.
private const val FLOOD_S = 2L
private const val FLOOD_LINES = 20_000

// why: lines of a mebicharacter each, past the 64 the bridge holds for a server.
private const val WAITING_LINES = 70
private const val WAITING_CHARS = 1024 * 1024

// why: read as JSON, each event is about 45 MB of objects, so holding them all takes more than a test's 2 GB of memory.
private const val PROGRESS_EVENTS = 64
private const val PROGRESS_VALUES = 512 * 1024

/** `splice mcp stdio` between a client's pipes and a server that misbehaves over HTTP. */
class McpStdioBridgeWireTest {
    private val threads = Executors.newCachedThreadPool()
    private val released = CountDownLatch(1)
    private val sessions = ConcurrentLinkedQueue<String>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
    }

    @AfterEach
    fun stop() {
        released.countDown()
        server.stop(0)
        threads.shutdownNow()
    }

    @Test
    fun `a client that has gone is not kept waiting for answers that never come`() {
        serve { exchange, message ->
            // One request gets no answer at all, the other an event stream that says nothing.
            if (message["id"].toString() == "4") {
                exchange.responseHeaders.add("Content-Type", EVENTS)
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.flush()
            }
            released.await()
        }
        val ran = bridged("$CALL\n${CALL.replace("4", "5")}\n", ByteArrayOutputStream())

        assertTrue(ran.get(BACKSTOP_S, TimeUnit.SECONDS))
    }

    @Test
    fun `a server that stops taking messages leaves later requests answered and the bridge able to end`() {
        serve { _, _ -> released.await() }
        val params = """"params":"${"x".repeat(WAITING_CHARS)}""""
        val notification = """{"jsonrpc":"2.0","method":"notifications/n",$params}"""
        val calls = (1..WAITING_LINES).map { """{"jsonrpc":"2.0","id":$it,"method":"tools/call",$params}""" }

        // behind a notification the server never takes, and beside requests it never answers
        val behind = answers("$notification\n".repeat(WAITING_LINES) + calls.last() + "\n")
        val beside = answers(calls.joinToString("\n", postfix = "\n"))

        assertEquals(listOf("$WAITING_LINES"), behind.map { it["id"].toString() })
        assertEquals("$WAITING_LINES", beside.last()["id"].toString())
        assertTrue(beside.size < WAITING_LINES / 2, "most were handed to the server: ${beside.size} refused")
        assertTrue((behind + beside).all { "error" in it })
    }

    @Test
    fun `a call that reports progress without end still gets its answer`() {
        val values = "0" + ",1".repeat(PROGRESS_VALUES)
        val progress = """{"jsonrpc":"2.0","method":"notifications/progress","params":[$values]}"""
        serve { exchange, _ ->
            exchange.responseHeaders.add("Content-Type", EVENTS)
            exchange.sendResponseHeaders(200, 0)
            repeat(PROGRESS_EVENTS) { exchange.responseBody.write("data: $progress\n\n".toByteArray()) }
            exchange.responseBody.write("data: {\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{}}\n\n".toByteArray())
        }
        val answered = CountDownLatch(1)
        val stdout = object : OutputStream() {
            override fun write(byte: Int): Unit = error("the bridge writes whole lines")

            override fun write(line: ByteArray) {
                if ("\"result\"" in line.decodeToString(0, minOf(line.size, CALL.length))) answered.countDown()
            }
        }
        // The client stays until it has its answer: one that has gone is waited for only a bounded time.
        val client = PipedWriter()
        val ran = bridged(PipedReader(client), stdout)
        client.write("$CALL\n")
        client.flush()

        assertTrue(answered.await(BACKSTOP_S, TimeUnit.SECONDS), "the call was never answered")
        client.close()
        assertTrue(ran.get(BACKSTOP_S, TimeUnit.SECONDS))
    }

    @Test
    fun `a request the server only pings under its own id is told it went unanswered`() {
        serve { exchange, _ -> reply(exchange, EVENTS, "data: {\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}\n\n") }

        val lines = answers("$CALL\n")

        assertEquals("ping", lines.first()["method"]?.jsonPrimitive?.content)
        assertTrue("error" in lines.last(), "$lines")
    }

    @Test
    fun `a stream that opens with a byte order mark loses no answer`() {
        serve { exchange, _ -> reply(exchange, EVENTS, "\uFEFFdata: {\"jsonrpc\":\"2.0\",\"id\":4,\"result\":{}}\n\n") }

        assertTrue("result" in answers("$CALL\n").single())
    }

    @Test
    fun `a media type that only starts like an event stream is read as the JSON it is`() {
        serve { exchange, _ -> reply(exchange, "text/event-stream-extra", """{"jsonrpc":"2.0","id":4,"result":{}}""") }

        assertTrue("result" in answers("$CALL\n").single())
    }

    @Test
    fun `only an accepted initialize gives the bridge its session`() {
        serve { exchange, message ->
            sessions += exchange.requestHeaders.getFirst("Mcp-Session-Id").orEmpty()
            if ("id" in message && message["method"]?.jsonPrimitive?.content == "initialize") {
                exchange.responseHeaders.add("Mcp-Session-Id", "first")
                reply(exchange, JSON, """{"jsonrpc":"2.0","id":1,"result":{}}""")
            } else {
                exchange.responseHeaders.add("Mcp-Session-Id", "other")
                exchange.sendResponseHeaders(403, -1)
            }
        }
        val refused = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

        answers("$INITIALIZE\n$refused\n$refused\n")

        assertEquals(listOf("", "first", "first"), sessions.toList())
    }

    @Test
    fun `a client that stops reading holds the server's stream back and still gets every line`() {
        serve { exchange, message ->
            exchange.responseHeaders.add("Mcp-Session-Id", "first")
            reply(exchange, JSON, """{"jsonrpc":"2.0","id":${message["id"]},"result":{}}""")
        }
        val flooded = CountDownLatch(1)
        val flooding = AtomicBoolean(false)
        val flood = object : McpStdioTransport by http() {
            override suspend fun listen(out: TerminalOutput) {
                if (!flooding.compareAndSet(false, true)) return
                withContext(Dispatchers.IO) {
                    repeat(FLOOD_LINES) { out.line("""{"jsonrpc":"2.0","method":"notifications/n"}""") }
                    flooded.countDown()
                }
            }
        }
        val stdout = ByteArrayOutputStream()
        val stalled = object : OutputStream() {
            override fun write(byte: Int) {
                released.await()
                stdout.write(byte)
            }
        }
        val ran = bridged("$INITIALIZE\n", stalled, flood)

        assertFalse(flooded.await(FLOOD_S, TimeUnit.SECONDS), "the whole flood is held in memory")
        released.countDown()
        assertTrue(ran.get(BACKSTOP_S, TimeUnit.SECONDS))
        assertEquals(FLOOD_LINES, stdout.toString(Charsets.UTF_8).lines().count { "notifications/n" in it })
    }

    private fun serve(answer: (HttpExchange, JsonObject) -> Unit) {
        server.createContext("/mcp") { exchange ->
            if (exchange.requestMethod == "POST") {
                val text = exchange.requestBody.readAllBytes().decodeToString()
                answer(exchange, Json.parseToJsonElement(text).jsonObject)
            } else {
                exchange.sendResponseHeaders(405, -1)
            }
            exchange.close()
        }
        server.start()
    }

    private fun reply(exchange: HttpExchange, type: String, body: String) {
        exchange.responseHeaders.add("Content-Type", type)
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun answers(input: String): List<JsonObject> {
        val stdout = ByteArrayOutputStream()
        bridged(input, stdout).get(BACKSTOP_S, TimeUnit.SECONDS)
        return stdout.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun http(): McpStdioTransport {
        val target = McpStdioTarget(URI("http://127.0.0.1:${server.address.port}/mcp"), emptyMap())
        return McpStreamableHttp(target, HttpClient.newHttpClient(), Dispatchers.IO)
    }

    private fun bridged(
        input: String,
        output: OutputStream,
        transport: McpStdioTransport = http(),
    ): Future<Boolean> = bridged(StringReader(input), output, transport)

    private fun bridged(
        input: Reader,
        output: OutputStream,
        transport: McpStdioTransport = http(),
    ): Future<Boolean> = threads.submit<Boolean> {
        val bridge = McpStdioBridge("t", transport, Dispatchers.IO, TerminalOutput {})
        runBlocking { bridge.run(BufferedReader(input), output) }
    }
}
