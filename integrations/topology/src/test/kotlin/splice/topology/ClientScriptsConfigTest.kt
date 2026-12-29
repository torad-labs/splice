// `[daemon] client_scripts`: whether sessions on the door run GPT's scripts themselves. Anything but true or false
// is a finding at its key, and a start leaves the line out with the switch off, because a switch that reads as set
// while it does nothing would leave a person sure it is off.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ClientScriptsConfigTest {
    @TempDir lateinit var directory: Path

    private fun read(stated: String): ConfigRead = ConfigFindings.read("[daemon]\n$stated\n", directory)

    @Test
    fun `a value that is no switch is refused at its key, and a start leaves it out with scripts off`() {
        for (value in listOf("\"true\"", "1")) {
            val refused = assertInstanceOf(ConfigRead.Refused::class.java, read("client_scripts = $value"), value)
            assertEquals(listOf("daemon.client_scripts"), refused.findings.map { it.path }, value)

            val file = Files.writeString(directory.resolve("splice.toml"), "[daemon]\nclient_scripts = $value\n")
            val started = TopologyLoader.loadForBoot(file).topology
            assertEquals(listOf("daemon.client_scripts"), started.off.map { it.part }, value)
            assertEquals(false, started.daemon.clientScripts, value)
        }
    }
}
