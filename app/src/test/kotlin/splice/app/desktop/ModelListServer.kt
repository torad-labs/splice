// A provider on loopback that answers every request with one model list: what a daemon test needs so its door, picker
// and catalog have something to serve.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** The list of an Anthropic provider that serves Claude Opus 5.5 alone, named as Anthropic names it. */
internal const val OPUS_LISTING = """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}]}"""

/** Answers [listing], a `/v1/models` body, to every request until it is closed. */
internal class ModelListServer(listing: String) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    /** Lists [ids] and nothing else about them. */
    constructor(ids: List<String>) : this(ids.joinToString(",", """{"data":[""", "]}") { """{"id":"$it"}""" })

    init {
        val answer = listing.toByteArray()
        server.executor = pool
        server.createContext("/") { exchange ->
            val _ = exchange.requestBody.readBytes()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
    }
}
