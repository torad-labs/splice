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

class DoorLateAckTest {
    @Test
    fun `late acknowledgment of an empty hook cannot confirm a later fetch on the same prompt`(
        @TempDir folder: Path,
    ) {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            requireNotNull(bridge.openPrompt())
            val hooks = Json.parseToJsonElement(Files.readString(folder.resolve(".agents/hooks.json"))).jsonObject
            val entry = hooks.getValue("splice-door").jsonObject.getValue("PreInvocation").jsonArray.single()
            val command = entry.jsonObject.getValue("command").jsonPrimitive.content
            val (fetch, confirm) = command.split(" && ", limit = 2)
            // Only the fetch reads the here-document. The shell keeps its variables and waits on
            // its original stdin until the second invocation has fetched but skipped its own ACK.
            val script = """
                {
                  $fetch
                } <<'INPUT' || exit 1
                {}
                INPUT
                echo
                echo FETCHED
                read -r release || exit 1
                $confirm
            """.trimIndent()
            val first = shell(script)
            try {
                val output = first.inputStream.bufferedReader()
                assertEquals("{}", output.readLine())
                assertEquals("FETCHED", output.readLine())
                assertTrue(bridge.contextReady)

                bridge.armOpeningContext("Unconfirmed later instructions")
                val second = shell(fetch)
                second.outputStream.use { it.write("{}".encodeToByteArray()) }
                val body = second.inputStream.bufferedReader().use { it.readText() }
                assertEquals(0, second.waitFor())
                assertTrue("Unconfirmed later instructions" in body, body)
                assertFalse(bridge.contextReady)

                first.outputStream.use { it.write("release\n".encodeToByteArray()) }
                output.use { it.readText() }
                val exit = first.waitFor()
                assertFalse(bridge.contextReady, "empty invocation confirmed another fetch (ACK exit $exit)")
            } finally {
                if (first.isAlive) first.destroyForcibly()
                first.waitFor()
            }
        }
    }

    private fun shell(script: String): Process =
        ProcessBuilder("sh", "-c", script).redirectError(ProcessBuilder.Redirect.DISCARD).start()
}
