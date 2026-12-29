package splice.setup.desktop

import com.sun.net.httpserver.HttpServer
import splice.core.util.EnvReader
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Path

/** A daemon that answers one Desktop route, for the splice whose state is in [state] and whose settings [env] holds. */
internal class DesktopControlServer(private val state: Path, private val env: EnvReader) {
    /** Runs [test] with settings that lead to the daemon, which answers [route] with [reply]. */
    suspend fun answering(route: String, reply: String, test: suspend (EnvReader) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(route) { ex ->
            val bytes = reply.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val portEnv = EnvReader { key ->
                if (key == "SPLICE_CONTROL_PORT") server.address.port.toString() else env(key)
            }
            MgmtKey(StatePaths(baseOverride = state, envReader = portEnv)).get()
            test(portEnv)
        } finally {
            server.stop(0)
        }
    }
}
