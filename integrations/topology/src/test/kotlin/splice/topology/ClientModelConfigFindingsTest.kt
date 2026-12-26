// A row's `client_model` at boot: two rows that name one Claude model, or one naming a model the client cannot know,
// leave the daemon no catalog to build for the provider (PresentedRows refuses them). `check-config` and boot read
// that as a finding at the provider's rows, as the daemon's own rule, instead of passing the file to a daemon that
// then stops at start. A finding names the key and never the value.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ClientModelConfigFindingsTest {
    @TempDir lateinit var directory: Path

    /** A provider served on the gateway with no head, whose two rows present [first] and [second] to the client. */
    private fun file(first: String, second: String): String =
        """
        [providers.box]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:8080/v1"
        auth = { kind = "api-key", env = "BOX_KEY" }

        [[providers.box.models]]
        id = "boreal-2-27b"
        context_window = 131072
        client_model = "$first"

        [[providers.box.models]]
        id = "qwen-local"
        context_window = 131072
        client_model = "$second"
        """.trimIndent() + "\n"

    private fun read(toml: String) = ConfigFindings.read(toml, directory, configDir = directory)

    @Test
    fun `two rows presenting one Claude model are refused at the provider's rows`() {
        val read = read(file("claude-sonnet-4-6", "claude-sonnet-4-6"))
        val findings = assertInstanceOf(ConfigRead.Refused::class.java, read, read.toString()).findings
        val rows = findings.filter { it.path == "providers.box" }
        assertEquals(1, rows.size, findings.toString())
        assertFalse("claude-sonnet-4-6" in rows.single().message, rows.single().message)
    }

    @Test
    fun `a row presenting a model the client cannot know is refused at the provider's rows`() {
        val read = read(file("boreal-large", "claude-sonnet-4-6"))
        val findings = assertInstanceOf(ConfigRead.Refused::class.java, read, read.toString()).findings
        val rows = findings.filter { it.path == "providers.box" }
        assertEquals(1, rows.size, findings.toString())
        assertFalse("boreal-large" in rows.single().message, rows.single().message)
    }

    @Test
    fun `rows presenting two different Claude models boot`() {
        val read = read(file("claude-sonnet-4-6", "claude-haiku-4-5"))
        assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString())
    }
}
