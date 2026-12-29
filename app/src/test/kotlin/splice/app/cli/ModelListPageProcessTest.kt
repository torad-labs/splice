// `splice models` asks an Anthropic list for its largest page whatever else its `models_url` holds, run as the installed
// command runs it: a child JVM on the app's main class. The test reads the query the provider's server got.
package splice.app.cli

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val LIST = """{"data":[{"id":"demo-1"}],"has_more":false}"""

class ModelListPageProcessTest {
    private val queries = CopyOnWriteArrayList<String>()

    private val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/models") { exchange ->
            exchange.use {
                queries += it.requestURI.rawQuery.orEmpty()
                val answer = LIST.toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, answer.size.toLong())
                it.responseBody.write(answer)
            }
        }
    }

    /** The query the provider's list is asked with when its `models_url` ends in [tail]. */
    private fun asked(tmp: Path, tail: String): String {
        val home = Files.createDirectories(tmp.resolve("home"))
        val keyFile = Files.writeString(tmp.resolve("box.key"), "synthetic-box-key")
        val address = "http://127.0.0.1:${provider.address.port}"
        val config = Files.writeString(
            tmp.resolve("splice.toml"),
            """
            [providers.box]
            dialect = "anthropic-passthrough"
            base_url = "$address"
            models_url = "$address/v1/models$tail"
            auth = { kind = "api-key", file = "$keyFile" }

            [[providers.box.models]]
            id = "demo-1"
            context_window = 200000
            """.trimIndent() + "\n",
        )
        val said = tmp.resolve("models.out")
        val builder = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Duser.home=$home",
            "-cp",
            System.getProperty("java.class.path"),
            "splice.app.MainKt",
            "models",
            "box",
        ).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(said.toFile())
        builder.environment().apply {
            keys.removeIf { it.startsWith("SPLICE_") || it.startsWith("CLAUDEX_") || it.startsWith("XDG_") }
            put("HOME", home.toString())
            put("SPLICE_CONFIG", config.toString())
            put("SPLICE_STATE_DIR", tmp.resolve("state").toString())
        }
        queries.clear()
        builder.start().waitFor()
        assertEquals(1, queries.distinct().size, "$tail: $queries\n${Files.readString(said)}")
        return queries.first()
    }

    @Test
    fun `only a limit of its own keeps a list from its largest page, and a fragment does not hide it`(
        @TempDir tmp: Path,
    ) {
        provider.start()
        try {
            assertEquals("rate_limit=1&limit=1000", asked(tmp, "?rate_limit=1"))
            assertEquals("limit=1000", asked(tmp, "#listed"))
            assertEquals("limit=50", asked(tmp, "?limit=50"))
        } finally {
            provider.stop(0)
        }
    }
}
