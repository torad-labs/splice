package splice.oauth

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** A provider's token endpoint on loopback, answering every request 200 with [body]. */
internal class TokenServer(body: String) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url = "http://127.0.0.1:${server.address.port}/token"

    init {
        server.createContext("/token") { ex ->
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
    }
}
