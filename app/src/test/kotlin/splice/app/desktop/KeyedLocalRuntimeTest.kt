// A local runtime that asks for a key (vLLM's --api-key) is listed with its models: the inventory asks it with the key
// a turn would send, as doctor does.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

private const val RUNTIME_KEY = "runtime-key"
private const val LIST = """{"object":"list","data":[{"id":"local-1","owned_by":"vllm","max_model_len":32768}]}"""

class KeyedLocalRuntimeTest {
    /** Lists its one model to a request that carries [RUNTIME_KEY], and answers 401 to any other. */
    private fun runtime(): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val keyed = exchange.requestHeaders.getFirst("Authorization") == "Bearer $RUNTIME_KEY"
            val listed = exchange.requestURI.path == "/v1/models"
            val status = when {
                !keyed -> 401
                listed -> 200
                else -> 404
            }
            val body = if (status == 200) LIST else "{}"
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        return server
    }

    @Test
    fun `a local runtime behind a key is listed with its models`(@TempDir tmp: Path) = runBlocking {
        val runtime = runtime()
        val port = TestPorts.reserve()
        val keyFile = Files.writeString(tmp.resolve("runtime.key"), RUNTIME_KEY)
        val config = Files.writeString(
            tmp.resolve("splice.toml"),
            """
            [daemon]
            control_port = $port
            [providers.box]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:${runtime.address.port}/v1"
            local = true
            auth = { kind = "api-key", file = "$keyFile" }
            [[providers.box.models]]
            id = "local-1"
            context_window = 32768
            """.trimIndent(),
        )
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val daemon = Daemon(
            topology = TopologyLoader.parse(Files.readString(config)),
            statePaths = paths,
            log = {},
            topologyPath = config,
            startup = DaemonStartup(traceStores = gatewayTraceStores(paths)),
        )
        val client = HttpClient(CIO)
        daemon.start()
        try {
            awaitListening(port)

            val reply = client.get("http://127.0.0.1:$port/api/models/local") {
                header("Authorization", "Bearer ${MgmtKey(paths).get()}")
            }

            val body = reply.bodyAsText()
            assertEquals(200, reply.status.value, body)
            val models = Json.parseToJsonElement(body).jsonObject.getValue("providers").jsonArray.single()
                .jsonObject.getValue("models").jsonArray
            assertEquals(listOf("local-1"), models.map { it.jsonObject.getValue("id").jsonPrimitive.content }, body)
        } finally {
            daemon.stop()
            client.close()
            runtime.stop(0)
        }
    }
}
