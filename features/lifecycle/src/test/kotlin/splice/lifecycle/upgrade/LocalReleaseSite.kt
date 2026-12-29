// A release site on loopback HTTP, which SPLICE_RELEASE_URL may name: it serves the releases list, as
// splice.torad.ai/download does, and one release's files, so a test reads both through the real fetch.
package splice.lifecycle.upgrade

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private const val HTTP_OK = 200
private const val HTTP_NOT_FOUND = 404

internal class LocalReleaseSite(releases: String = "[]", files: Path? = null) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/releases.json") { exchange ->
            val body = releases.toByteArray()
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        if (files != null) {
            createContext("/") { exchange ->
                val file = files.resolve(exchange.requestURI.path.removePrefix("/"))
                if (Files.isRegularFile(file)) {
                    exchange.sendResponseHeaders(HTTP_OK, Files.size(file))
                    exchange.responseBody.use { Files.copy(file, it) }
                } else {
                    exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
                    exchange.close()
                }
            }
        }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}
