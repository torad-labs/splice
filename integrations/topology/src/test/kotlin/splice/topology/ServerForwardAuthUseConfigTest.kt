package splice.topology

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerForwardAuth
import java.nio.file.Path

internal class ServerForwardAuthUseConfigTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `forward auth records key use unless disabled in its own table`() {
        assertTrue(read("").recordKeyUse)
        assertFalse(read("record_key_use = false").recordKeyUse)
    }

    private fun read(option: String): ServerForwardAuth {
        val toml = """
            [providers.box]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:8080/v1"
            auth = { kind = "api-key", env = "SPLICE_FIXTURE_KEY" }
            [[providers.box.models]]
            id = "test-model"
            label = "test-model"
            context_window = 131072

            [server]
            listen = "127.0.0.1:3443"
            commands = ["box"]

            [server.forward_auth]
            allow = ["owner@team.example"]
            $option
        """.trimIndent()
        val config = assertInstanceOf(ConfigRead.Ready::class.java, ConfigFindings.read(toml, directory, directory))
        return checkNotNull(config.topology.server.forwardAuth)
    }
}
