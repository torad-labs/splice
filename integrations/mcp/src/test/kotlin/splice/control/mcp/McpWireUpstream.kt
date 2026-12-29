package splice.control.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** One request as it arrived on the socket. */
internal data class WireAsked(val verb: String, val message: JsonObject?, val sessions: List<String>) {
    val method: String? get() = JsonScalars.str(message, "method")
    val id: String get() = message?.get("id").toString()
}

/** What the upstream sends back. With [held], its connection stays open after [body] until the test ends. */
internal data class WireAnswer(
    val body: String,
    val status: Int = HttpStatus.OK,
    val type: String = "application/json",
    val held: Boolean = false,
)

/** A Streamable HTTP MCP server on a real socket, which gives session `up-1`, `up-2`, … and answers everything but the
 *  handshake from [script]. */
internal class McpWireUpstream(private val script: (WireAsked) -> WireAnswer) : AutoCloseable {
    val asked = CopyOnWriteArrayList<WireAsked>()
    private val ended = CountDownLatch(1)
    private val pool = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = pool
        createContext("/", ::serve)
        start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}/server"

    fun seen(method: String): List<WireAsked> = asked.filter { it.method == method }

    override fun close() {
        ended.countDown()
        server.stop(0)
        pool.shutdownNow()
    }

    private fun serve(exchange: HttpExchange) = exchange.use {
        val body = exchange.requestBody.readBytes().decodeToString()
        val message = body.ifEmpty { null }?.let { Json.parseToJsonElement(it).jsonObject }
        val request = WireAsked(exchange.requestMethod, message, exchange.requestHeaders["Mcp-Session-Id"].orEmpty())
        asked += request
        val answer = when {
            request.verb == "DELETE" -> WireAnswer("")
            request.method == "notifications/initialized" -> WireAnswer("", HttpStatus.ACCEPTED)
            else -> script(request)
        }
        if (request.method == "initialize") {
            exchange.responseHeaders["Mcp-Session-Id"] = "up-${seen("initialize").size}"
        }
        exchange.responseHeaders["Content-Type"] = answer.type
        exchange.sendResponseHeaders(answer.status, 0)
        exchange.responseBody.write(answer.body.toByteArray())
        exchange.responseBody.flush()
        if (answer.held) ended.await()
    }
}
