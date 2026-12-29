// NEW: a content block of a kind the backend cannot carry is replaced by a line naming the kind, so the model knows
// something was left out. A block whose `type` is JSON null was named "null", as if that were a kind. Sent through a
// real head, read off the request the provider got.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class UntypedBlockTurnTest {
    @Test
    fun `a block whose type is null is told to the model as an unknown block`(@TempDir tmp: Path) = runBlocking {
        val provider = MockChatGptUpstream()
        val head = HeadServer(
            provider = TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "codex", label = "claudex"),
                    catalog = solCatalog(),
                    pinnedModel = "gpt-5.6-sol",
                    auth = UntypedBlockLogin,
                    locations = ProviderLocations(baseUrl = provider.baseUrl),
                    watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
                    loginCommand = "claudex login",
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(tmp = tmp),
        )
        val client = HttpClient(CIO)
        head.start()
        try {
            val answer = client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,"messages":[""" +
                        """{"role":"user","content":[{"type":"text","text":"look at this"},{"type":null}]}]}""",
                )
            }
            assertEquals(200, answer.status.value, answer.bodyAsText())

            val sent = provider.upstreamBodies.single().second
            assertTrue("[unknown block omitted by " in sent, sent)
            assertFalse("[null block omitted by " in sent, sent)
        } finally {
            head.stop()
            client.close()
            provider.stop()
        }
    }
}

private object UntypedBlockLogin : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-one", "acct-one")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}
