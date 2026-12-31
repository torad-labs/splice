package splice.app.failure

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.AGENT_HEADER
import splice.head.scripted.ClientRequest
import splice.head.scripted.Family
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

class ChildRetryIdentityTest {
    @Test
    fun `a successful child cannot reopen the parent automatic retry budget`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val interrupted = reply { body("<html><body>Sign in to continue.</body></html>") }
            provider.script(
                interrupted,
                interrupted,
                interrupted,
                reply { anthropicAnswer("Child finished") },
                interrupted,
                interrupted,
                interrupted,
            )
            val client = anthropic().client
            val parent = ClientRequest(session = "shared-retry", text = "Check the build.")
            val first = client.send(parent)
            assertTrue(Family.R in first.families(), first.describe())
            assertEquals(3, provider.requests.size)

            val child = client.send(parent.copy(headers = mapOf(AGENT_HEADER to "worker-9")))
            assertEquals("Child finished", child.text, child.describe())
            assertEquals(4, provider.requests.size)

            val fallback = client.send(parent.copy(stream = false))
            assertEquals(7, provider.requests.size, fallback.describe())
            assertTrue(Family.P in fallback.families(), fallback.describe())
            assertFalse(Family.R in fallback.families(), fallback.describe())
        }
    }
}
