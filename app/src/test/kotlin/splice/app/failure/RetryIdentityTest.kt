package splice.app.failure

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ClientRequest
import splice.head.scripted.Family
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

class RetryIdentityTest {
    // A 200 without a stream event consumes the original send and both fresh transport retries.
    private val interrupted = reply { body("<html><body>Sign in to continue.</body></html>") }

    private fun prompt(system: String, effort: Boolean = false) = ClientRequest(
        session = "retry-identity",
        text = "Check the build.",
        extra = buildJsonObject {
            put("system", system)
            if (effort) putJsonObject("output_config") { put("effort", "high") }
        },
    )

    private fun assertResends(answer: ClientAnswer) {
        assertTrue(Family.R in answer.families(), answer.describe())
        ClientLines.assertLine(answer, "Claude Code sends this turn again.")
    }

    @Test
    fun `collect fallback without output_config exhausts the automatic resend but a person can still send`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(*Array(6) { interrupted }, reply { anthropicAnswer("Recovered") })
            val client = anthropic().client
            assertResends(client.send(prompt("Use staging.", effort = true)))
            assertEquals(3, provider.requests.size)

            val same = prompt("Use staging.")
            val fallback = client.send(same.copy(stream = false))
            assertEquals(6, provider.requests.size, fallback.describe())
            assertTrue(Family.P in fallback.families(), fallback.describe())
            assertFalse(Family.R in fallback.families(), fallback.describe())

            val manual = client.send(same)
            assertEquals("Recovered", manual.text, manual.describe())
            assertEquals(7, provider.requests.size)
        }
    }

    @Test
    fun `changing only the system instructions gives the new prompt its own automatic resend`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(*Array(6) { interrupted }, reply { anthropicAnswer("Checked production") })
            val client = anthropic().client
            assertResends(client.send(prompt("Use staging.")))
            assertEquals(3, provider.requests.size)

            val changed = prompt("Use production.")
            val first = client.send(changed)
            assertEquals(6, provider.requests.size, first.describe())
            assertResends(first)
            val recovered = client.send(changed)
            assertEquals("Checked production", recovered.text, recovered.describe())
            assertEquals(7, provider.requests.size)
        }
    }

    @Test
    fun `successful recovery closes the retry budget before the next identical user send`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val client = anthropic().client
            val same = prompt("Use staging.")
            listOf("First result", "Second result").forEachIndexed { index, result ->
                provider.script(interrupted, interrupted, interrupted, reply { anthropicAnswer(result) })
                val first = client.send(same)
                assertEquals(index * 4 + 3, provider.requests.size, first.describe())
                assertResends(first)
                val recovered = client.send(same)
                assertEquals(result, recovered.text, recovered.describe())
                assertEquals(index * 4 + 4, provider.requests.size)
            }
        }
    }
}
