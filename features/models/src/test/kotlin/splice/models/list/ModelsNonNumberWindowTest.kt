// NEW: a window published as "NaN" or "Infinity" is no number. It parsed as one, so it read as 0 or as the largest
// Long and hid the real window under the next name in the same row. Run as `splice models` over a local endpoint.
package splice.models.list

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.ModelEntry
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import java.net.InetSocketAddress

private const val LISTED = """{"data":[{"id":"fits","context_length":"NaN","context_window":8192},
    {"id":"over","context_length":"Infinity","context_window":4096}]}"""

class ModelsNonNumberWindowTest {
    @Test
    fun `a window that is no number is passed over for the next name in the row`() {
        val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/models") { request ->
                val bytes = LISTED.toByteArray()
                request.sendResponseHeaders(200, bytes.size.toLong())
                request.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "http://127.0.0.1:${endpoint.address.port}/v1",
            auth = AuthConfig(kind = "api-key"),
            models = listOf(ModelEntry("fits", contextWindow = 8_192), ModelEntry("over", contextWindow = 8_192)),
            local = false,
        )
        val lines = mutableListOf<String>()
        val command = ModelsCommand(
            ModelConfigurationSource { ModelConfiguration("/fixture/splice.toml", mapOf("box" to provider)) },
            ModelCredentialSource { _, _, _ -> "synthetic-key" },
            TerminalOutput { lines.add(it) },
        )

        val agrees = try {
            command.models(emptyList(), EnvReader { null })
        } finally {
            endpoint.stop(0)
        }

        val fits = lines.single { " fits " in it }
        assertTrue(fits.endsWith(" 8192"), "the list serves the 8192 it declares, with nothing to say: $fits")
        val over = lines.single { " over " in it }
        assertTrue("the endpoint serves 4096;" in over, over)
        assertFalse(agrees, "a row above what the endpoint serves needs a decision: $lines")
    }
}
