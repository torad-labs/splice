package splice.models.list

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.ModelEntry
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import java.net.InetSocketAddress

class ModelsCommandTest {
    // `splice models --help` dropped the flag and ran the whole report, a request to every
    // provider. The verb takes [provider] and --all, once each; any other word prints the usage and
    // reads neither the configuration nor a credential.
    @Test
    fun `a word models does not name prints usage and reaches no provider`() {
        val refused = listOf(
            listOf("--help"),
            listOf("-h"),
            listOf("known", "-h"),
            listOf("known", "other"),
            listOf("--all", "--all"),
        )
        for (args in refused) {
            val lines = mutableListOf<String>()
            val command = ModelsCommand(
                ModelConfigurationSource { error("$args must not load the configuration") },
                ModelCredentialSource { _, _, _ -> error("$args must not read a credential") },
                TerminalOutput { lines.add(it) },
            )
            assertFalse(command.models(args, EnvReader { null }), "$args")
            assertEquals(listOf("usage: splice models [provider] [--all]"), lines, "$args")
        }
    }

    @Test
    fun `an unknown provider names its configuration without reading credentials`() {
        val lines = mutableListOf<String>()
        val command = ModelsCommand(
            ModelConfigurationSource { ModelConfiguration("/fixture/splice.toml", mapOf("known" to clientProvider())) },
            ModelCredentialSource { _, _, _ -> error("an unknown provider must not read a credential") },
            TerminalOutput { lines.add(it) },
        )

        assertFalse(command.models(listOf("missing"), EnvReader { null }))
        assertEquals(
            listOf(
                "splice: no provider 'missing' in /fixture/splice.toml",
                "  declared: known",
            ),
            lines,
        )
    }

    @Test
    fun `a failed provider does not hide a later provider from the report`() {
        val lines = mutableListOf<String>()
        val invalid = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "https://example.invalid",
            auth = AuthConfig(kind = "api-key"),
            modelsUrl = "://invalid",
        )
        val command = ModelsCommand(
            ModelConfigurationSource {
                ModelConfiguration(
                    "/fixture/splice.toml",
                    linkedMapOf("broken" to invalid, "later" to clientProvider()),
                )
            },
            ModelCredentialSource { _, _, _ -> null },
            TerminalOutput { lines.add(it) },
        )

        assertFalse(command.models(emptyList(), EnvReader { null }))
        assertTrue(lines.any { it.contains("could not be asked") })
        assertTrue(lines.any { it.contains("later") }, "the report must not short-circuit after the first fault")
        assertTrue(lines.any { it.contains("your own Claude login") })
    }

    @Test
    fun `NO_COLOR in the caller's env reaches the report, which is then its plain text`() {
        // The report used to paint with raw SGR constants whatever the env said, so NO_COLOR, a dumb
        // TERM and a pipe all received escape bytes. Both runs render the same no-network provider.
        val painted = render(mapOf("TERM" to "xterm-256color"))
        val plain = render(mapOf("TERM" to "xterm-256color", "NO_COLOR" to ""))
        assertTrue(painted.any { ESC in it }, "the control run carried no colour, so the arm below proves nothing")
        assertFalse(plain.any { ESC in it }, "an SGR sequence reached a NO_COLOR report: $plain")
        assertEquals(painted.map { it.replace(SGR, "") }, plain, "colour is never the only carrier")
    }

    @Test
    fun `a local runtime's tagged list is one row for the model it declares, and the rest join only when opted in`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { request ->
            val body = """{"data":[{"id":"qwen3:latest"},{"id":"boreal-2"}]}""".encodeToByteArray()
            request.sendResponseHeaders(200, body.size.toLong())
            request.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val local = ProviderConfig(
                dialect = Dialect.OPENAI_CHAT,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                auth = AuthConfig(kind = "api-key"),
                models = listOf(ModelEntry("qwen3", "Qwen 3", contextWindow = 32_768)),
            )
            val optedIn = local.copy(discovery = ModelDiscoveryConfig(local = true))

            assertEquals("1 declared · 0 discovered · 1 kept out · 0 need a decision", summary(local))
            assertEquals("1 declared · 1 discovered · 0 kept out · 0 need a decision", summary(optedIn))
        } finally {
            server.stop(0)
        }
    }

    /** The last line of [provider]'s report, which counts its rows. */
    private fun summary(provider: ProviderConfig): String {
        val lines = mutableListOf<String>()
        ModelsCommand(
            ModelConfigurationSource { ModelConfiguration("/fixture/splice.toml", mapOf("mine" to provider)) },
            ModelCredentialSource { _, _, _ -> null },
            TerminalOutput { lines.add(it) },
        ).models(listOf("--all"), EnvReader { null })
        return lines.last().trim()
    }

    private fun render(env: Map<String, String>): List<String> {
        val lines = mutableListOf<String>()
        ModelsCommand(
            ModelConfigurationSource { ModelConfiguration("/fixture/splice.toml", mapOf("mine" to clientProvider())) },
            ModelCredentialSource { _, _, _ -> null },
            TerminalOutput { lines.add(it) },
        ).models(emptyList(), EnvReader { env[it] })
        return lines
    }

    private fun clientProvider() = ProviderConfig(
        dialect = Dialect.ANTHROPIC_PASSTHROUGH,
        baseUrl = "https://example.invalid",
        auth = AuthConfig(kind = "client"),
    )
}

private const val ESC = "\u001B"
private val SGR = Regex("\u001B\\[[0-9;]*m")
