// The doctor's "tools" section: the seatd splice requires and the optional programs it works beside, as the executable
// reads them. A reader with nothing to say has no such section, and only a missing required tool turns the report red.
package splice.diagnostics.doctor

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

class DoctorToolsSectionTest {

    @Test
    fun `each reading is a row in the tools section, at its own level`(@TempDir tmp: Path) {
        val tools = ToolsRead { _, _ ->
            listOf(
                ToolReading("claude-desktop", ToolLevel.WARN, "not installed", "install Claude Desktop"),
                ToolReading("agy", ToolLevel.INFO, "found"),
                ToolReading("systemd", ToolLevel.OK, "found"),
                ToolReading("seatd", ToolLevel.FAIL, "not installed", "install seatd"),
            )
        }
        val section = sections(tmp, tools).getValue(TOOLS_SECTION)
        assertEquals(
            listOf(CheckStatus.WARN, CheckStatus.INFO, CheckStatus.OK, CheckStatus.FAIL),
            section.map { it.status },
            section.toString(),
        )
        assertEquals("install Claude Desktop", section.first().fix)
    }

    @Test
    fun `a machine with no tool to say has no tools section at all`(@TempDir tmp: Path) {
        assertFalse(TOOLS_SECTION in sections(tmp, ToolsRead { _, _ -> emptyList() }))
    }

    @Test
    fun `a reader that throws is one crashed row, not a dead report`(@TempDir tmp: Path) {
        val sections = sections(tmp, ToolsRead { _, _ -> error("boom") })
        val row = sections.getValue(TOOLS_SECTION).single()
        assertTrue("check crashed" in row.detail, row.detail)
        assertTrue("installation" in sections, "the other sections still ran")
    }

    private fun sections(tmp: Path, tools: ToolsRead): Map<String, List<DoctorCheck>> {
        val env = mapOf(
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_BIN_DIR" to Files.createDirectories(tmp.resolve("bin")).toString(),
            "SPLICE_SHARE_DIR" to Files.createDirectories(tmp.resolve("share")).toString(),
            "PATH" to tmp.resolve("bin").toString(),
            "SPLICE_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
            "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
        )
        val quiet = TerminalOutput { }
        val reads = ExecutableReads(tools = tools)
        val doctor = DoctorCommand(quiet, quiet, DoctorTestPorts.noJar, DoctorTestPorts.silentLocal, reads = reads)
        return doctor.collect(EnvReader { env[it] }).sections.toMap()
    }
}
