// splice.toml's `[desktop]` table as it is split out of the file: its header holds no value, so reading a table that is
// right records no failure, and a value that can't be read still gets its finding.
package splice.core.topology.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import splice.core.util.HandledFailures

class DesktopTomlTest {
    @BeforeEach
    fun freshFailures() {
        HandledFailures.clearForTests()
    }

    @Test
    fun `a table that reads right records no failed read`() {
        val text = "[daemon]\ncontrol_port = 3096\n\n[desktop]\ncode_window = 320000\nseat_group = \"crew\"\n" +
            "mcp_exclude = [\"exa\"]\n"

        val read = DesktopToml.split(text).read

        assertEquals(DesktopConfig(codeWindow = 320_000, seatGroup = "crew", mcpExclude = listOf("exa")), read.config)
        assertEquals(emptyList<String>(), read.findings.map { it.path })
        assertEquals(emptyList<String>(), HandledFailures.recent().map { it.operation })
    }

    @Test
    fun `a value that can't be read still has its finding, and so does a list of tables`() {
        assertEquals(
            listOf("desktop.code_window"),
            DesktopToml.split("[desktop]\ncode_window = nonsense\n").read.findings.map { it.path },
        )
        assertEquals(
            listOf("desktop.mcp_exclude"),
            DesktopToml.split("[desktop]\nmcp_exclude = \"exa\"\n").read.findings.map { it.path },
        )
        assertEquals(listOf("desktop"), DesktopToml.split("[[desktop]]\n").read.findings.map { it.path })
    }
}
