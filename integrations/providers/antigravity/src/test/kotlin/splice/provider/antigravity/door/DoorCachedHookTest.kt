package splice.provider.antigravity.door

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DoorCachedHookTest {
    @TempDir
    lateinit var folder: Path

    @Test
    fun `opening command cached by agy delivers changed tool context exactly once in the same prompt`() {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Private project.")
            val cached = installedCommand()
            assertDelivery(bridge, cached, "Private project.")

            bridge.armOpeningContext("Local project. No remaining tasks.")
            assertDelivery(bridge, cached, "Local project. No remaining tasks.")
        }
    }

    @Test
    fun `a consumed command cannot take the replacement prompt opening context`() {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            val first = requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Original instructions")
            val old = installedCommand()
            assertDelivery(bridge, old, "Original instructions")
            bridge.endPrompt(first, "completed")

            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Replacement instructions")
            assertIsolated(bridge, old, "Replacement instructions")
            assertDelivery(bridge, installedCommand(), "Replacement instructions")
        }
    }

    @Test
    fun `replacement with no opening instructions can use its own cached command for later tool context`() {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            val first = requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Original instructions")
            val old = installedCommand()
            assertDelivery(bridge, old, "Original instructions")
            bridge.endPrompt(first, "completed")

            requireNotNull(bridge.openPrompt())
            val cached = installedCommand()
            assertEquals(0 to "{}", execute(cached))
            bridge.armOpeningContext("Later replacement note")
            assertIsolated(bridge, old, "Later replacement note")
            assertDelivery(bridge, cached, "Later replacement note")
        }
    }

    private fun assertIsolated(bridge: DoorToolBridge, stale: String, note: String) {
        val (exit, output) = execute(stale)
        assertTrue(exit != 0)
        assertFalse(note in output)
        assertFalse(bridge.contextReady)
    }

    private fun assertDelivery(bridge: DoorToolBridge, command: String, note: String) {
        assertFalse(bridge.contextReady)
        val (exit, output) = execute(command)
        assertEquals(0, exit, "cached PreInvocation command failed for $note")
        val step = Json.parseToJsonElement(output).jsonObject.getValue("injectSteps").jsonArray.single()
        val text = step.jsonObject.getValue("systemMessage").jsonObject.getValue("systemMessage").jsonPrimitive.content
        assertEquals(note, text.substringAfter('\n'))
        assertTrue(bridge.contextReady)
        assertEquals(0 to "{}", execute(command))
    }

    private fun installedCommand(): String {
        val hooks = Json.parseToJsonElement(Files.readString(folder.resolve(".agents/hooks.json"))).jsonObject
        val commands = hooks.getValue("splice-door").jsonObject.getValue("PreInvocation").jsonArray
        return commands.single().jsonObject.getValue("command").jsonPrimitive.content
    }

    private fun execute(command: String): Pair<Int, String> {
        val process = ProcessBuilder("sh", "-c", command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { it.write("{}".encodeToByteArray()) }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output.trim()
    }
}
