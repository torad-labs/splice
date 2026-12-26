// `splice add` asks a local runtime about its new rows as boot will: with the provider's key, and holding a row to
// thinking where the provider asks for it. A row the add let through and boot refuses keeps the daemon from starting.
// The runtime is a loopback HttpServer that answers as Ollama does, and only to a caller with the key.
package splice.app

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import splice.core.topology.ProviderConfig
import splice.topology.TopologyLoader
import java.net.InetSocketAddress

class RuntimeRowsTest {
    private val runtime: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @BeforeEach
    fun start() {
        runtime.createContext("/") { exchange ->
            val known = exchange.requestHeaders.getFirst("Authorization") == "Bearer real-key"
            val body = when (exchange.requestURI.path) {
                "/api/version" -> """{"version":"0.30.5"}"""
                "/v1/models" -> """{"data":[{"id":"gemma3"}]}"""
                "/api/show" ->
                    """{"capabilities":["completion","tools"],"model_info":{"gemma3.context_length":40960}}"""
                else -> "{}"
            }.toByteArray()
            exchange.sendResponseHeaders(if (known) 200 else 401, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        runtime.start()
    }

    @AfterEach
    fun stop() {
        runtime.stop(0)
    }

    private fun provider(quirks: String = ""): ProviderConfig = TopologyLoader.parse(
        """
        [providers.ollama]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:${runtime.address.port}/v1"
        auth = { kind = "api-key", env = "OLLAMA_API_KEY" }
        $quirks
        """.trimIndent(),
    ).providers.getValue("ollama")

    @Test
    fun `a runtime that wants the key is asked with it, and its verdict on a row is heard`() {
        val answer = RuntimeRows()(provider(), "real-key", mapOf("gemma3" to 4_096L, "typo" to 4_096L))
        assertEquals(null, answer.unchecked)
        assertEquals(setOf("typo"), answer.refused.keys)
    }

    @Test
    fun `a model that cannot think is refused where the provider asks for thinking`() {
        val thinking = provider("quirks = { reasoning_effort = true }")
        val answer = RuntimeRows()(thinking, "real-key", mapOf("gemma3" to 4_096L))
        assertTrue("thinking" in answer.refused.getValue("gemma3"), answer.toString())
        val unasked = RuntimeRows()(provider(), "real-key", mapOf("gemma3" to 4_096L))
        assertEquals(emptyMap<String, String>(), unasked.refused)
    }
}
