// NEW: #523. A retiring head hands its 5h output-token window to the next daemon and finishes the answers it is in
// the middle of. A turn that was recording its usage as the head retired used to add to the window afterwards and
// write it, over what the next daemon had counted since.
package splice.head.usage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.MockChatGptUpstream
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.storage.io.AsyncFileIo
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

// why 10s: each step here follows the one before at once; this only bounds a head that never reaches it, so a failure
// reads as one instead of hanging.
private const val STEP_BOUND_MS = 10_000L

// why 700: unlike the one output token the held turn bills, so the window says whose count the file holds.
private const val NEXT_DAEMON_TOKENS = 700L

private class RetiredUsageAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-usage", "acct-usage")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** Wall time that, once [hold] is called, stops the next reader where it stands until [release]. */
private class HeldClock : WallClock {
    private val armed = AtomicBoolean(false)
    private val released = CountDownLatch(1)
    val reached = CountDownLatch(1)

    fun hold() = armed.set(true)

    fun release() = released.countDown()

    override fun invoke(): Long {
        if (armed.compareAndSet(true, false)) {
            reached.countDown()
            released.await()
        }
        return System.currentTimeMillis()
    }
}

class RetiredUsageWindowTest {
    @Test
    fun `a turn recording its usage as the head retires leaves the window the next daemon wrote`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        val usageFile = tmp.resolve("usage.json")
        val rateLimitFile = tmp.resolve("ratelimit.json")
        val clock = HeldClock()
        val mock = MockChatGptUpstream()
        val base = headDeps(tmp, gate = InflightGate(maxInflight = { 4 }, maxQueued = { 4 }))
        val head = HeadServer(
            provider = object : Provider by responses(mock.baseUrl) {
                override val finishesTurnsWhenRetired: Boolean get() = true
            },
            listenPort = 0,
            deps = base.copy(stores = base.stores.copy(usageStore = UsageStore(usageFile, rateLimitFile, clock))),
        )
        val client = HttpClient(CIO) {
            engine { requestTimeout = 90_000 }
            defaultRequest { bearerAuth("test-inference-token") }
        }
        mock.resetHold()
        head.start()
        awaitListening(head.port)
        try {
            val answering = CompletableDeferred<Unit>()
            val turn = async(Dispatchers.IO) { client.heldTurn(head.port, answering) }
            withTimeout(STEP_BOUND_MS) { answering.await() }

            // The answer ends, and the turn stops in the middle of recording what it billed.
            clock.hold()
            mock.releaseHold()
            assertTrue(clock.reached.await(STEP_BOUND_MS, TimeUnit.MILLISECONDS), "the turn reached its usage record")

            assertEquals(1, withTimeout(STEP_BOUND_MS) { head.retire() }, "the turn already answering is kept")
            // The next daemon reads the window as it starts, serves a turn and writes what it counted.
            UsageStore(usageFile, rateLimitFile).apply {
                appendOutputTokens(NEXT_DAEMON_TOKENS)
                flushNow()
            }

            clock.release()
            val body = withTimeout(STEP_BOUND_MS) { turn.await() }
            assertTrue(body.contains("message_stop"), "the client reads its answer to the end: ${body.takeLast(300)}")
            withTimeout(STEP_BOUND_MS) { head.finish(STEP_BOUND_MS) }
            // A write the retired head still had queued for the window runs now, not a second from now.
            AsyncFileIo.expediteUnder(tmp)
            assertTrue(AsyncFileIo.drain(), "the file lane ran what it held")

            assertEquals(
                NEXT_DAEMON_TOKENS,
                UsageStore(usageFile, rateLimitFile).readState().outputTokens5h,
                "the window on disk is the next daemon's, not the retired head's older copy",
            )
        } finally {
            clock.release()
            mock.releaseHold()
            head.stop()
            client.close()
            mock.stop()
        }
    }

    /** A streamed turn the upstream holds after its first delta, read to its end.
     *  [answering] completes at that delta. */
    private suspend fun HttpClient.heldTurn(port: Int, answering: CompletableDeferred<Unit>): String =
        preparePost("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
                    """"system":"You are a test. SCENARIO:hold","messages":[{"role":"user","content":"go"}]}""",
            )
        }.execute { response ->
            val channel = response.bodyAsChannel()
            val body = StringBuilder()
            while (true) {
                val line = channel.readLine() ?: break
                body.append(line).append('\n')
                if (line.startsWith("event: content_block_delta")) answering.complete(Unit)
            }
            body.toString()
        }

    private fun responses(baseUrl: String): Provider = TestResponsesProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "codex", label = "claudex"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            ),
            pinnedModel = "gpt-5.6-sol",
            auth = RetiredUsageAuth(),
            locations = ProviderLocations(baseUrl = baseUrl),
            watchdog = WatchdogBudget(600.seconds, 600.seconds, 900.seconds),
            loginCommand = "claudex login",
        ),
        reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
    )
}
