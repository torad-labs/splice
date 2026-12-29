// The compact-turn watchdog budget, driven through the REAL production path — HeadServer over HTTP,
// TurnDriveFactory wiring the budget, the idlepre mock acknowledging and then going silent — because
// a direct test of WatchdogBudget.forCompact proves the arithmetic while nothing proves the factory
// ever calls it (the shape of gap DR-7's acceptance wall exists to close).
//
// One head PER ARM, same 1s first-output / 20s streamIdle tiers, different whole-turn wall.
//
// V4-125 INVERTED THE NORMAL ARM, and the inversion is why it now matches its compact sibling. It
// used to be reaped by the 1s first-output cap, and its wall sat far away (30s) purely so the reap
// could not be beaten to the tick — sharing the compact arm's 4s wall let a slow CI runner reach the
// wall first (coverage run 33549293551 failed this arm at the first-output assertion; locally it took
// 3.7s). The tier is a PROBE now: it reaps nothing, so there is no race left to dodge, and a normal
// turn silent after the handshake is HELD until the whole-turn wall ends it, exactly as a compact
// turn is.
//
// A COMPACT turn has no first-output tier at all, so the only thing that can end it is its 4s
// whole-turn wall — which surfaces as the spent turn budget's line. Live
// provenance (2026-09-01 14:07): the first compaction on the corrected tier died at "no first output
// within the 300s first-output cap". When the tier was merely RAISED to the wall, gate run 33575037270
// failed this arm on a loaded runner: two pollers on one deadline, and the idle poller won the
// tick and named the wrong cap (the coin flip WatchdogBudget.forCompact's KDoc describes).
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.transport.UpstreamClient
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.time.Duration.Companion.seconds

// Failure-handling slice 2: each ending is the head's line for its cause (final-design.md section 10). The 4s wall
// is a spent turn budget; the first-output tier, had it ended the turn, would be a stall before the first byte.
private const val TOTAL_CAP = "[splice] claudex made no progress for 4 seconds."
private const val FIRST_OUTPUT_TIER = "did not start answering in time"

/** What the head's log says when a turn silent past the first-output tier is held because its path lives. */
private const val FIRST_OUTPUT_PROBE = "first-output tier on a live path"

private class CapFakeAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-cap", "acct-cap")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerCompactCapTest(@param:TempDir private val root: Path) {

    private val mock = MockChatGptUpstream()
    private var built = 0
    private val client = HttpClient(CIO) {
        defaultRequest { bearerAuth("test-inference-token") }
    }

    /** A turn's whole answer beside its head's own log, which every failed assertion prints. The log used to be
     *  discarded (`log = {}`): when CI failed the compact arm on 2026-09-23 (e622436c) the wire held message_start and
     *  pings with no terminal frame, and nothing recorded which path closed it — the seal writes nothing when it
     *  believes the client gone, and only this log says so. */
    private data class Ended(val sse: String, val headLog: List<String>) {
        /** Whether the watchdog asked the turn's path if it lives because the first-output tier had passed. */
        val probedAtFirstOutput: Boolean get() = headLog.any { FIRST_OUTPUT_PROBE in it }

        override fun toString() = "$sse\n-- head log --\n${headLog.joinToString("\n")}"
    }

    @AfterAll
    fun tearDown() {
        client.close()
        mock.stop()
    }

    private fun head(watchdog: WatchdogBudget, log: LogSink): HeadServer {
        val tmp = Files.createDirectory(root.resolve("head-${built++}"))
        return HeadServer(
            provider = TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "codex", label = "claudex"),
                    catalog = solCatalog(),
                    pinnedModel = "gpt-5.6-sol",
                    auth = CapFakeAuth(),
                    locations = ProviderLocations(baseUrl = mock.baseUrl),
                    watchdog = watchdog,
                    loginCommand = "claudex login",
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                log = log,
            ),
        )
    }

    // Drives one turn through a head built for this arm's budget; the mock stalls 6s per attempt.
    private suspend fun turnOn(watchdog: WatchdogBudget, system: String): Ended {
        val headLog = ConcurrentLinkedQueue<String>()
        val server = head(watchdog) { headLog.add(it.trimEnd()) }
        server.start()
        val port = server.port
        awaitListening(port)
        try {
            return Ended(turn(port, system), headLog.toList())
        } finally {
            server.stop()
        }
    }

    private suspend fun turn(port: Int, system: String): String =
        client.post("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":8000,
                    "system":"$system",
                    "messages":[{"role":"user","content":"go"}]}""",
            )
        }.bodyAsText()

    // The system prompt carries Claude Code's verbatim summarizer marker, so the gateway classifies
    // the turn as a compaction (Compact.kt) and TurnDriveFactory hands it forCompact(). Both kinds of turn end on the
    // same cap, so the wire cannot say which budget a turn ran on. The normal turn beside it, silent in the same way
    // under the same budget, is what shows that the head's log can.
    @Test
    fun `a compact turn silent after the handshake survives the first-output cap and dies only on the total cap`() =
        runTest {
            val budget = WatchdogBudget(1.seconds, 20.seconds, 4.seconds)
            val normalTurn = async { turnOn(budget, "SCENARIO:idlepre You are a test.") }
            val compact = turnOn(
                budget,
                "SCENARIO:idlepre You are tasked with summarizing conversations for another agent.",
            )
            val normal = normalTurn.await()
            val sse = compact.sse
            assertTrue(sse.contains("overloaded_error"), "a stall is an honest, retryable failure: $compact")
            assertFalse(
                sse.contains(FIRST_OUTPUT_TIER),
                "a compaction's pre-output silence must not be judged on the 1s first-output tier: $compact",
            )
            assertTrue(normal.probedAtFirstOutput, "a normal turn is judged on the 1s first-output tier: $normal")
            assertFalse(compact.probedAtFirstOutput, "a compaction has no first-output tier to be judged on: $compact")
            // The whole-turn cap cancels the TURN, so it surfaces as the spent turn budget's line (as
            // HeadServerFoldTest's NF-03 arm pins), not the first-output tier's — which is exactly the
            // discriminator: the 1s tier would have said its own line.
            assertTrue(sse.contains(TOTAL_CAP), "only the progress deadline may end this silent turn: $compact")
        }
}
