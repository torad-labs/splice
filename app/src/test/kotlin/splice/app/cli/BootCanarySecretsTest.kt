// What the install boot canary (`splice check-boot`) writes of a provider's addresses into its scratch splice.toml: a
// credential can sit in any of them, and the candidate daemon must ask none of the person's servers for anything.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val URL_CANARY = "synthetic-url-secret"

class BootCanarySecretsTest {
    /** The scratch splice.toml the candidate was started on, for a person's file whose one provider has [lines]. */
    private fun scratchConfig(root: Path, lines: String): String {
        val config = root.resolve("splice.toml")
        Files.writeString(
            config,
            """
            |[daemon]
            |control_port = ${TestPorts.reserve()}
            |
            |[providers.demo]
            |dialect = "openai-chat"
            |auth = { kind = "api-key", env = "CANARY_API_KEY" }
            |local = false
            |$lines
            |
            |[[providers.demo.models]]
            |id = "demo-1"
            |context_window = 200000
            |
            """.trimMargin(),
        )
        val captured = root.resolve("captured.toml")
        val said = mutableListOf<String>()
        val code = BootCanary(
            EnvReader { name -> if (name == "SPLICE_CONFIG") config.toString() else null },
            TerminalOutput { said += it },
            child = CanaryChild { scratch ->
                Files.copy(scratch.config, captured)
                listOf("/bin/sh", "-c", "exit 7")
            },
        ).check()
        assertEquals(1, code, "$said")
        assertTrue(Files.exists(captured), "the candidate was never started: $said")
        return Files.readString(captured)
    }

    @Test
    fun `an address whose query holds an at sign loses the whole query, with a path or without one`(
        @TempDir root: Path,
    ) {
        val text = scratchConfig(
            root,
            """
            |base_url = "https://host.invalid?mail=a@b&token=$URL_CANARY"
            |models_url = "https://user:$URL_CANARY@host.invalid/models?mail=a@b&token=$URL_CANARY"
            """.trimMargin(),
        )
        assertFalse(URL_CANARY in text, "a secret crossed into the scratch config")
        assertTrue("base_url = \"https://host.invalid\"" in text, text)
        assertTrue("models_url = \"https://host.invalid/models\"" in text, text)
    }

    @Test
    fun `a pool server's health path keeps its path and loses its query`(@TempDir root: Path) {
        val text = scratchConfig(
            root,
            """
            |[[providers.demo.upstreams]]
            |name = "one"
            |url = "https://host.invalid/v1"
            |health_path = "/ready?token=$URL_CANARY"
            """.trimMargin(),
        )
        assertFalse(URL_CANARY in text, "a secret crossed into the scratch config")
        assertTrue("health_path = \"/ready\"" in text, text)
    }

    @Test
    fun `the address a provider reports its window at is not asked by the candidate`(@TempDir root: Path) {
        val text = scratchConfig(
            root,
            """
            |base_url = "https://host.invalid/v1"
            |served_window = { url = "https://host.invalid/props?token=$URL_CANARY", field = "n_ctx" }
            """.trimMargin(),
        )
        assertFalse(URL_CANARY in text, "a secret crossed into the scratch config")
        assertFalse("served_window" in text, text)
        assertTrue("base_url = \"https://host.invalid/v1\"" in text, text)
    }
}
