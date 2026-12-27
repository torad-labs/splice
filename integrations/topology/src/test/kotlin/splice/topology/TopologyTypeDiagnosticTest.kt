// A malformed topology must identify the key, line and required shape without repeating
// operator-owned values, wherever the part that is off is said.
package splice.topology

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private const val MARKER = "OPERATOR_VALUE_MUST_NOT_LEAVE_FILE"

class TopologyTypeDiagnosticTest {
    private fun said(root: Path, text: String): String {
        val config = root.resolve("splice.toml")
        Files.writeString(config, text.trimIndent() + "\n")
        return TopologyLoader.loadOrMaterialize(config).off.joinToString("\n") { it.text() }
    }

    @Test
    fun `a quoted provider table still names its exact nested key`(@TempDir root: Path) {
        val rendered = said(
            root,
            """
            [providers."demo.part"]
            dialect = "openai-chat"
            base_url = "https://demo.invalid"
            auth = { kind = "api-key", env = "DEMO_KEY" }
            [providers."demo.part".extra_headers]
            x_probe = { nested = "$MARKER" }
            """,
        )

        assertTrue(rendered.startsWith("providers.demo.part is off (line 6): extra_headers.x_probe expects"), rendered)
        assertTrue(rendered.contains("line 6"), rendered)
        assertTrue(rendered.contains("quoted string"), rendered)
        assertFalse(rendered.contains(MARKER))
    }

    @Test
    fun `a quoted header key is identified without its table value`(@TempDir root: Path) {
        val rendered = said(
            root,
            """
            [providers.demo]
            dialect = "openai-chat"
            base_url = "https://demo.invalid"
            auth = { kind = "api-key", env = "DEMO_KEY" }
            [providers.demo.extra_headers]
            "x-probe" = { nested = "$MARKER" }
            """,
        )

        assertTrue(rendered.startsWith("providers.demo is off (line 6): extra_headers.x-probe expects"), rendered)
        assertTrue(rendered.contains("line 6"), rendered)
        assertTrue(rendered.contains("quoted string"), rendered)
        assertFalse(rendered.contains(MARKER))
    }

    @Test
    fun `an inline table in extra headers names the nested key without its value`(@TempDir root: Path) {
        val rendered = said(
            root,
            """
            [providers.demo]
            dialect = "openai-chat"
            base_url = "https://demo.invalid"
            auth = { kind = "api-key", env = "DEMO_KEY" }
            extra_headers = { x_probe = { nested = "$MARKER" } }
            """,
        )

        assertTrue(rendered.startsWith("providers.demo is off (line 5): extra_headers.x_probe expects"), rendered)
        assertTrue(rendered.contains("line 5"), rendered)
        assertTrue(rendered.contains("quoted string"), rendered)
        assertFalse(rendered.contains(MARKER))
    }

    @Test
    fun `a string in numeric port names the expected integer without echoing it`(@TempDir root: Path) {
        val rendered = said(
            root,
            """
            [heads.x]
            provider = "p"
            port = "$MARKER"
            discovery_prefix = "claude-x--"
            pinned_model = "m"
            """,
        )

        assertTrue(rendered.startsWith("heads.x is off (line 3): port expects"), rendered)
        assertTrue(rendered.contains("line 3"), rendered)
        assertTrue(rendered.contains("integer"), rendered)
        assertFalse(rendered.contains(MARKER))
    }
}
