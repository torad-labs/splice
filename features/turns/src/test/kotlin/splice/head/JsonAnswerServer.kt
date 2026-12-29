package splice.head

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** A fresh, started loopback upstream that answers every request with [status] and the JSON [body]. The caller stops
 *  it. */
internal fun jsonAnswerServer(status: Int, body: String): HttpServer =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
