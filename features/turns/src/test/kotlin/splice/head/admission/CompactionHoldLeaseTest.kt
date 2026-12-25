// NEW: what a provider holds for a turn (BuiltTurn.onEnd, a llama-server slot lease) ends when a restart's hold turns
// the compaction away. The end was registered only after the hold, so a compaction refused there left its slot reading
// as busy for as long as the daemon ran.
package splice.head.admission

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.TestResponsesProvider
import splice.head.headDeps
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.TurnEnd
import splice.upstream.Waiter
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val HOLD_MS = 600_000L

// why: a behavior that is wrong never ends the lease, so the wait needs an end of its own; a loaded machine is not one.
private val HANG_BACKSTOP = 5.minutes

private object LeaseAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok", "acct")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** A provider whose turn holds something until it hears the turn's end. */
private class Leasing(private val base: Provider) : Provider by base {
    val ended = CompletableDeferred<Unit>()

    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(onEnd = TurnEnd { ended.complete(Unit) })
}

class CompactionHoldLeaseTest {
    @Test
    fun `a compaction turned away by a restart's hold gives back what its provider held`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val held = CompletableDeferred<Unit>()
        val provider = Leasing(base())
        val head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                gate = InflightGate({ 1 }),
                log = {},
                // The head's waiter paces the hold's poll: its first wait says the compaction is held.
                seams = HeadDeps.HeadSeams(
                    waiter = Waiter { ms ->
                        held.complete(Unit)
                        delay(ms)
                    },
                ),
            ),
        )
        val client = HttpClient(CIO)
        head.start()
        try {
            head.compactionHold.hold(HOLD_MS)
            // The stopping head may answer or close the connection: either way the client sends it again elsewhere.
            val refused = async { runCatching { client.compact(head.port) } }
            withTimeout(HANG_BACKSTOP) { held.await() }
            assertFalse(provider.ended.isCompleted, "a held compaction still has its slot")

            head.stop()

            refused.await()
            withTimeout(HANG_BACKSTOP) { provider.ended.await() }
        } finally {
            head.stop()
            client.close()
        }
    }

    private suspend fun HttpClient.compact(port: Int) = post("http://127.0.0.1:$port/v1/messages") {
        bearerAuth("test-inference-token")
        header("Content-Type", "application/json")
        header("x-claude-code-session-id", "sess-held-compaction")
        setBody(COMPACTION)
    }

    private fun base() = TestResponsesProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "openai", label = "openai"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-openai--",
                models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            ),
            pinnedModel = "gpt-5.6-sol",
            auth = LeaseAuth,
            // Nothing is sent: the compaction is refused before it goes upstream.
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:1"),
            watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
        ),
        reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
    )
}

/** Claude Code's own summarizer marker makes this a compaction (CompactClassifier). */
private const val COMPACTION = """{"model":"claude-openai--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
    """"system":"You are tasked with summarizing conversations for another agent.",""" +
    """"messages":[{"role":"user","content":"compact"}]}"""
