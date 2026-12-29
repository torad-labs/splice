// A release site on loopback HTTP, which SPLICE_RELEASE_URL may name: it serves the releases list, as
// splice.torad.ai/download does, so a test reads the channel through the real fetch.
package splice.lifecycle.upgrade

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress

internal class LocalReleaseSite(releases: String) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/releases.json") { exchange ->
            val body = releases.toByteArray()
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)

    private companion object {
        const val HTTP_OK = 200
    }
}
