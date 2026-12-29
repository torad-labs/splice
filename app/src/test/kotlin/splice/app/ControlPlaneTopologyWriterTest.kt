// The control plane hands the console a topology writer over the file the daemon booted from,
// reading it with the real loader.
package splice.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.BootedTopology
import splice.core.util.EnvReader
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val FILE = "[daemon]\neffort = \"high\"\n"

class ControlPlaneTopologyWriterTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `the control plane wires a writer over the booted file`() {
        val file = tmp.resolve("splice.toml").also { Files.writeString(it, FILE) }
        val paths = StatePaths(
            baseOverride = tmp.resolve("state"),
            envReader = EnvReader { name -> tmp.toString().takeIf { name == "HOME" } },
        )
        val plane = ControlPlane(
            DaemonEnvironment(paths, ConfigService(paths), MgmtKey(paths), { }),
            { },
            BootedTopology(path = file),
        )
        PortZeroPlane.serve(plane) { srv ->
            val writer = checkNotNull(srv.ports.topology) { "the control plane must offer a topology writer" }
            assertEquals(file, writer.path, "the writer edits the file the daemon booted from")
            assertEquals("{\"effort\":\"high\"}", writer.current()["daemon"].toString(), "read by the real loader")

            val stamp = Files.getLastModifiedTime(file)
            Files.writeString(file, " " + FILE.replace("high", "low"))
            Files.setLastModifiedTime(file, stamp)
            assertEquals("low", writer.read().daemon.effort)
            Files.writeString(file, "[daemon")
            assertThrows<IllegalArgumentException> { writer.current() }
            Files.writeString(file, FILE)
            assertEquals("high", writer.read().daemon.effort)
        }
    }
}
