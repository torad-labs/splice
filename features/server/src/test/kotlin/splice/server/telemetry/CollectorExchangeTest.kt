// What passes between the telemetry relay and the operator's collector beside the telemetry itself
// (docs/specs/server-mode.md, F8), over the listener: the collector is told the encoding and nothing else a client put
// in its content type, and an answer that is too long, never ends or has a type that cannot be read is a failure of
// the collector, which the laptop is told of.
package splice.server.telemetry

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerTelemetry
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class CollectorExchangeTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()
    private val workers = Executors.newCachedThreadPool()

    /** The content type of each request the collector was sent. */
    private val types = LinkedBlockingQueue<String>()

    /** Held until the test ends, so an answer that waits on it never ends while the test looks. */
    private val testOver = CountDownLatch(1)

    @Volatile
    private var answer: (HttpExchange) -> Unit = { it.sendResponseHeaders(200, -1) }

    private val collector = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        createContext("/") { exchange ->
            exchange.use {
                exchange.requestBody.readAllBytes()
                types += exchange.requestHeaders.getFirst("Content-Type").orEmpty()
                answer(exchange)
            }
        }
        start()
    }

    @AfterEach
    fun stop() {
        testOver.countDown()
        rig.close()
        collector.stop(0)
        workers.shutdownNow()
    }

    private fun open(): String {
        val telemetry = ServerTelemetry(forwardTo = "http://127.0.0.1:${collector.address.port}")
        rig.open(state, listOf(StandInHead(1)), rig.config.copy(telemetry = telemetry))
        return rig.keyFor("ann@team.example")
    }

    /** What the relay answers a laptop with [key] that exports an empty batch of logs as [type]. */
    private fun export(key: String, type: String = "application/json"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/server/otlp/v1/logs"))
            .timeout(Duration.ofSeconds(WITHIN_S))
            .header("Content-Type", type)
            .header("Authorization", "Bearer $key")
            .POST(HttpRequest.BodyPublishers.ofString("""{"resourceLogs":[]}"""))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** Answers [status] with a body of [bytes] bytes that never comes to its end. */
    private fun unending(status: Int, bytes: Int): (HttpExchange) -> Unit = { exchange ->
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, 0)
        exchange.responseBody.write(ByteArray(bytes) { ' '.code.toByte() })
        exchange.responseBody.flush()
        testOver.await()
    }

    @Test
    fun `the collector is told the encoding and no parameter a client put beside it`() {
        val key = open()
        assertEquals(200, export(key, "application/json; charset=utf-8; note=$key").statusCode())
        assertEquals("application/json", types.poll(WITHIN_S, TimeUnit.SECONDS))
    }

    @Test
    fun `a collector that is busy is passed on at once, whatever body it is still sending`() {
        val key = open()
        answer = unending(status = 429, bytes = 1)
        val refused = export(key)
        assertEquals(503, refused.statusCode())
        assertTrue("answered 429" in refused.body(), refused.body())
    }

    @Test
    fun `a collector's answer past any an exporter reads is a failed export, not one held in memory`() {
        val key = open()
        answer = unending(status = 200, bytes = 2 * 1024 * 1024)
        val refused = export(key)
        assertEquals(502, refused.statusCode(), refused.body())
        assertTrue("telemetry collector" in refused.body(), refused.body())
    }

    @Test
    fun `a collector that stops in the middle of its answer is a failed export, not one that waits for good`() {
        val key = open()
        answer = unending(status = 200, bytes = 1)
        val refused = export(key)
        assertEquals(502, refused.statusCode(), refused.body())
        assertTrue("didn't finish its answer" in refused.body(), refused.body())
    }

    @Test
    fun `a collector whose answer names no readable type is a failed export, and the next good one is answered`() {
        val key = open()
        answer = { exchange ->
            exchange.responseHeaders.add("Content-Type", "invalid")
            exchange.sendResponseHeaders(200, -1)
        }
        val refused = export(key)
        assertEquals(502, refused.statusCode(), refused.body())
        assertTrue("telemetry collector" in refused.body(), refused.body())

        answer = { it.sendResponseHeaders(200, -1) }
        val good = export(key)
        assertEquals(200, good.statusCode(), good.body())
        assertEquals("application/json", good.headers().firstValue("Content-Type").orElse(""))
    }
}

// Past the ten seconds the relay itself gives a collector; nothing here waits this long unless the test is failing.
private const val WITHIN_S = 20L
