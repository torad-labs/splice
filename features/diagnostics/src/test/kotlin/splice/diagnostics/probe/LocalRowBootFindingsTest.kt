// What boot says of a local runtime that is up and does not serve splice.toml's rows. The gateway serves every
// provider, so one with no head is asked about like any other. The runtime is a loopback HttpServer answering as
// Ollama does.
package splice.diagnostics.probe

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.TopologyFinding
import splice.core.util.EnvReader
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import java.net.InetSocketAddress
import java.nio.file.Path

class LocalRowBootFindingsTest {
    @TempDir
    lateinit var tmp: Path

    private val runtime: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @BeforeEach
    fun start() {
        runtime.createContext("/") { exchange ->
            when (exchange.requestURI.path) {
                "/api/version" -> answer(exchange, 200, """{"version":"0.30.5"}""")
                "/v1/models" -> answer(exchange, 200, """{"data":[{"id":"qwen3:4b"}]}""")
                "/api/show" -> answer(exchange, 200, """{"model_info":{"qwen3.context_length":40960}}""")
                else -> answer(exchange, 404, "{}")
            }
        }
        runtime.start()
    }

    @AfterEach
    fun stop() {
        runtime.stop(0)
    }

    private fun answer(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun provider(window: Long): String = """
        [providers.ollama]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:${runtime.address.port}/v1"
        auth = { kind = "api-key", env = "NONE" }
        models = [{ id = "qwen3:4b", context_window = $window }, { id = "ghost:1b", context_window = 4096 }]
    """.trimIndent()

    /** What boot says of the rows: one both a head and the gateway serve is one finding (ConfigFindings). A head's value
     *  that could move to its provider is another finding's business (GatewayMoveChecks). */
    private fun findings(toml: String): List<TopologyFinding> {
        val env = EnvReader { name -> tmp.toString().takeIf { name == "XDG_CONFIG_HOME" } }
        val read = ConfigFindings.read(toml, stateBase = tmp, runtimes = LocalRowBootFindings(env))
        return assertInstanceOf(ConfigRead.Ready::class.java, read).warnings.filter { it.move == null }
    }

    @Test
    fun `a provider no head runs has every row its runtime refuses named under the provider`() {
        val found = findings(provider(window = 65_536))
        assertEquals(
            listOf("providers.ollama.models[qwen3:4b].context_window", "providers.ollama.models[ghost:1b]"),
            found.map { it.path },
        )
        assertTrue(found.first().message.contains("65536"), found.first().message)
    }

    @Test
    fun `a window the gateway reads from the head is one finding, at the head that writes it`() {
        val head = """
            [heads.local]
            provider = "ollama"
            port = 3901
            discovery_prefix = "claude-local--"
            pinned_model = "qwen3:4b"
            context_window = 65536
        """.trimIndent()
        assertEquals(
            listOf("heads.local.context_window", "providers.ollama.models[ghost:1b]"),
            findings(provider(window = 8_192) + "\n" + head).map { it.path },
        )
    }

    @Test
    fun `a window the provider sets over its rows is named there`() {
        val wide = provider(window = 8_192).replace("dialect =", "context_window = 65536\ndialect =")
        assertEquals(
            listOf("providers.ollama.context_window", "providers.ollama.models[ghost:1b]"),
            findings(wide).map { it.path },
        )
    }
}
