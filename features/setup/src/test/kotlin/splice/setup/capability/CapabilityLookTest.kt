package splice.setup.capability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.diagnostics.doctor.ToolLevel
import splice.usage.testing.installedProfiler
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class CapabilityLookTest {
    @Test
    fun `doctor offers systemd tools only where the installed front has a build for this CPU`(@TempDir home: Path) {
        val paths = mapOf("HOME" to home.toString(), "SPLICE_SHARE_DIR" to home.toString(), "PATH" to home.toString())
        val env = EnvReader(paths::get)
        fun systemd(arch: String) = UserHome.within(home) {
            val facts = CapabilityLook(env, osName = "Linux", arch = arch).read(topology = null)
            CapabilityTools(facts).readings().singleOrNull { it.name == "systemd" }?.level
        }
        assertNull(systemd("amd64"))
        Files.createFile(home.resolve("splice-mcp-front"))
        assertNull(systemd("aarch64"))
        assertEquals(ToolLevel.WARN, systemd("x86_64"))
        for (name in listOf("systemctl", "systemd-run")) {
            check(Files.createFile(home.resolve(name)).toFile().setExecutable(true))
        }
        assertEquals(ToolLevel.OK, systemd("amd64"))
    }

    @Test
    fun `profiler ignores relative or malformed entries and resolves the first executable file`(@TempDir dir: Path) {
        val first = Files.createDirectory(dir.resolve("first"))
        Files.createDirectory(first.resolve("asprof"))
        val second = Files.createDirectory(dir.resolve("second"))
        val tool = Files.createFile(dir.resolve("controller"))
        check(tool.toFile().setExecutable(true))
        Files.createSymbolicLink(second.resolve("asprof"), tool)
        val last = Files.createDirectory(dir.resolve("last"))
        check(Files.createFile(last.resolve("asprof")).toFile().setExecutable(true))
        val relative = Path.of("").toAbsolutePath().relativize(last)
        val path = listOf("", relative, "bad\u0000entry", first, second, last).joinToString(File.pathSeparator)
        assertEquals(tool.toRealPath(), installedProfiler(EnvReader { if (it == "PATH") path else null }))
    }
}
