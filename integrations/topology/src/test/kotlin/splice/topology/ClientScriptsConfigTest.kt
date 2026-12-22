// `[daemon] client_scripts`: whether sessions on the door run GPT's scripts themselves. Anything but true or false
// refuses boot, because a switch that reads as set while it does nothing would leave a person sure it is off.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ClientScriptsConfigTest {
    @TempDir lateinit var directory: Path

    private fun read(stated: String): ConfigRead = ConfigFindings.read("[daemon]\n$stated\n", directory)

    @Test
    fun `the switch reads as written, and an absent one states nothing`() {
        val written = listOf("client_scripts = false" to false, "client_scripts = true" to true, "" to null)
        for ((stated, value) in written) {
            val ready = assertInstanceOf(ConfigRead.Ready::class.java, read(stated))
            assertEquals(value, ready.topology.daemon.clientScripts, stated)
        }
    }

    @Test
    fun `a value that is no switch refuses boot at its key`() {
        for (value in listOf("\"true\"", "1")) {
            val refused = assertInstanceOf(ConfigRead.Refused::class.java, read("client_scripts = $value"), value)
            assertEquals(listOf("daemon.client_scripts"), refused.findings.map { it.path }, value)
        }
    }
}
