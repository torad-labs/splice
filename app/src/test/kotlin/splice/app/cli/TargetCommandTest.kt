package splice.app.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val DEFAULT_PORT = 3096
private const val TOML_PORT = 4103
private const val SAVED_PORT = 4104
private const val LEGACY_PORT = 4105
private const val MODERN_PORT = 4106

class TargetCommandTest {
    @Test
    fun `target never creates a starter or state and returns only location data`(@TempDir home: Path) {
        val state = home.resolve("selected state")
        val vars = mutableMapOf(
            "HOME" to home.toString(),
            "CLAUDEX_STATE_DIR" to home.resolve("legacy").toString(),
            "SPLICE_STATE_DIR" to home.resolve("modern").toString(),
            "UNRELATED" to "never-print-this",
        )
        val output = mutableListOf<String>()
        val command = TargetCommand(EnvReader { vars[it] }, { output.add(it) })
        fun expect(path: Path, port: Int) {
            output.clear()
            assertEquals(0, runBlocking { command.run() })
            val expected = buildJsonObject {
                put("stateDir", path.toString())
                put("controlPort", port)
            }
            assertEquals(expected.toString(), output.single())
        }
        expect(home.resolve("modern"), DEFAULT_PORT)
        assertFalse(Files.list(home).use { it.findAny().isPresent })
        val file = home.resolve("explicit file.toml")
        vars["SPLICE_CONFIG"] = file.toString()
        Files.writeString(file, "[daemon] # selected\nstate_dir = \"~/selected state\"\ncontrol_port = 4103\n")
        expect(state, TOML_PORT)
        assertFalse(Files.exists(state))
        Files.createDirectory(state)
        Files.writeString(state.resolve("mgmt-key"), "not-for-output")
        Files.writeString(state.resolve("config.json"), """{"controlPort":4104}""")
        expect(state, SAVED_PORT)
        vars["CONTROL_PROXY_PORT"] = "4105"
        expect(state, LEGACY_PORT)
        vars["SPLICE_CONTROL_PORT"] = "4106"
        expect(state, MODERN_PORT)
    }

    @Test
    fun `an invalid selection prints no guessed target or config values`(@TempDir home: Path) {
        val file = Files.writeString(home.resolve("invalid.toml"), "[daemon]\ncontrol_port = \"fixture-secret\"\n")
        val env = EnvReader { if (it == "SPLICE_CONFIG") file.toString() else null }
        val output = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val command = TargetCommand(env, { output.add(it) }, { diagnostics.add(it) })
        assertEquals(CONFIG_REFUSED_EXIT, runBlocking { command.run() })
        assertEquals(emptyList<String>(), output)
        assertFalse("fixture-secret" in diagnostics.single())
    }

    @Test
    fun `diagnostic arguments cannot turn a read into an ensure`() {
        val parser = CommandParser()
        assertNotNull(parser.parse(arrayOf("target", "--json")))
        assertNull(parser.parse(arrayOf("target", "--json", "--start")))
        assertNull(parser.parse(arrayOf("ensure-launch", "--json")))
    }
}
