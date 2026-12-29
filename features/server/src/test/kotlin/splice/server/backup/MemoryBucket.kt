// An S3-compatible bucket on loopback for the backup tests (docs/specs/server-mode.md, F14): it keeps what is put,
// answers a key it lacks with S3's NoSuchKey document, and lets a test act as a put arrives.
package splice.server.backup

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import splice.core.topology.ServerBackup
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.function.Consumer

internal class MemoryBucket : AutoCloseable {
    /** Runs as the put of a key arrives, with the key, before it is kept. */
    @Volatile
    var asPutArrives: Consumer<String> = Consumer { }

    private val objects = ConcurrentHashMap<String, ByteArray>()
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        createContext("/") { exchange -> exchange.use { answer(it) } }
        start()
    }

    /** `[server.backup]` naming this bucket, snapshotting every hour. */
    val config: ServerBackup = ServerBackup(
        to = "s3://$BUCKET/$PREFIX",
        endpoint = "http://127.0.0.1:${server.address.port}",
        region = "us-east-1",
        pathStyle = true,
        accessKeyEnv = "K",
        secretKeyEnv = "S",
        every = "1h",
    )

    /** What is kept at [key], or null when nothing is. */
    fun kept(key: String): ByteArray? = objects["/$BUCKET/$PREFIX/$key"]

    /** Every key kept, as the backup names it. */
    fun keys(): Set<String> = objects.keys.map { it.removePrefix("/$BUCKET/$PREFIX/") }.toSet()

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
    }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val body = exchange.requestBody.use { it.readBytes() }
        if (exchange.requestMethod == "PUT") {
            asPutArrives.accept(path.removePrefix("/$BUCKET/$PREFIX/"))
            objects[path] = body
            exchange.sendResponseHeaders(HTTP_OK, -1)
            return
        }
        val found = objects[path]
        val bytes = found ?: "<Error><Code>NoSuchKey</Code></Error>".toByteArray()
        exchange.sendResponseHeaders(if (found == null) HTTP_NOT_FOUND else HTTP_OK, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}

private const val BUCKET = "team-state"
private const val PREFIX = "prod"
private const val HTTP_OK = 200
private const val HTTP_NOT_FOUND = 404
