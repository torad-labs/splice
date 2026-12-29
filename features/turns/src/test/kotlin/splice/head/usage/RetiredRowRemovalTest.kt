// NEW: #523. The next daemon counts each turn a retired head left when one of its own turns ends, then removes that
// turn's file. Where the file cannot be removed, every later turn found it again and added its cost to the session
// again, for as long as the daemon ran. The session's cost has to hold that turn once however long its file stays.
package splice.head.usage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.model.TurnPrice
import splice.core.perf.PerfKeys
import splice.core.perf.PerfModelTotal
import splice.core.perf.PerfSnapshot
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.MockChatGptUpstream
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.headStores
import splice.head.perf.PerfRowMeta
import splice.head.perf.PerfStats
import splice.head.perf.PerfTranscriptIds
import splice.head.perf.SessionTotals
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val LEFT_MODEL = "claude-opus-5-5"
private const val LEFT_SESSION = "a6b15bd7-1c2d-4e5f-8a9b-0c1d2e3f4a5b"

/** When the left turn ended, and the moment the totals read as now: a second later, so its total has not gone idle. */
private const val LEFT_AT = 3_000L
private const val NOW = 4_000L

/** 100000 input tokens and 1000 output at the card below. */
private const val LEFT_USD = 0.525

private const val TURN =
    """{"model":"gpt-5.6-sol","max_tokens":64,"stream":true,"messages":[{"role":"user","content":"hello"}]}"""

private val PRICE = TurnPrice(
    ModelCatalog(
        discoveryPrefix = "claude-anthropic--",
        models = listOf(
            ModelEntry(
                LEFT_MODEL,
                contextWindow = 1_000_000,
                rates = ModelRates(5.00, cacheRead = 0.50, output = 25.00),
            ),
        ),
        defaultContextWindow = 1_000_000,
        pinnedModel = LEFT_MODEL,
    ),
)

private class LeftRowAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-test", "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

class RetiredRowRemovalTest {

    @Test
    fun `a left turn whose file cannot be removed is in its session's cost once, and its file goes once it can`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val perfFile = tmp.resolve("perf.jsonl")
        val leftDir = tmp.resolve("perf-retired")
        leaveOneTurn(perfFile)
        val totals = SessionTotals(tmp.resolve("session-totals.json"), PRICE, WallClock { NOW })
        val mock = MockChatGptUpstream()
        val head = HeadServer(
            provider = provider(mock.baseUrl),
            listenPort = 0,
            deps = headDeps(tmp).copy(stores = headStores(tmp).copy(perfStats = PerfStats(perfFile, totals = totals))),
        )
        val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
        Files.setPosixFilePermissions(leftDir, PosixFilePermissions.fromString("r-x------"))
        try {
            head.start()
            awaitListening(head.port)
            // The retiring daemon wrote one request-log line; each turn served here adds one, and by the time a
            // turn's line is on disk every turn before it has looked at what the retired head left.
            repeat(3) { served ->
                client.turn(head.port)
                awaitRows(perfFile, 2 + served)
            }
            assertEquals(1, leftDir.listDirectoryEntries().size, "the left turn's file could not be removed")
            assertEquals(1L, leftTotal(totals).turns, "three turns ended while its file stayed, and it is counted once")
            assertEquals(LEFT_USD, leftTotal(totals).usd, 1e-9)

            Files.setPosixFilePermissions(leftDir, PosixFilePermissions.fromString("rwx------"))
            client.turn(head.port)
            withTimeout(10.seconds) { while (leftDir.listDirectoryEntries().isNotEmpty()) delay(20.milliseconds) }
            assertEquals(1L, leftTotal(totals).turns, "removing the file adds nothing to its session")
        } finally {
            Files.setPosixFilePermissions(leftDir, PosixFilePermissions.fromString("rwx------"))
            head.stop()
            client.close()
            mock.stop()
            AsyncFileIo.drain()
            totals.flushNow()
        }
    }

    /** A retired daemon ends one turn of [LEFT_SESSION]: its row is left beside [perfFile] for the next daemon. */
    private fun leaveOneTurn(perfFile: Path) {
        val retiring = PerfStats(perfFile)
        retiring.retired.retire()
        retiring.record(
            PerfRowMeta(
                model = LEFT_MODEL,
                outcome = "ok",
                compact = false,
                session = LEFT_SESSION.take(8),
                transcript = PerfTranscriptIds(sessionId = LEFT_SESSION),
            ),
            PerfSnapshot(
                marks = emptyMap(),
                counters = mapOf(
                    PerfKeys.IN_TOKENS to 100_000L,
                    PerfKeys.OUT_TOKENS to 1_000L,
                    PerfKeys.CACHED_TOKENS to 0L,
                    PerfKeys.CACHE_WRITE_TOKENS to 0L,
                ),
            ),
            at = LEFT_AT,
        )
    }

    private fun leftTotal(totals: SessionTotals): PerfModelTotal =
        totals.totalFor(LEFT_SESSION)!!.models.getValue(LEFT_MODEL)

    private suspend fun HttpClient.turn(port: Int) {
        val answer = post("http://127.0.0.1:$port/v1/messages") {
            header("Content-Type", "application/json")
            setBody(TURN)
        }.bodyAsText()
        check(answer.contains("message_stop")) { answer.take(300) }
    }

    private suspend fun awaitRows(perfFile: Path, count: Int) = withTimeout(10.seconds) {
        while (Files.readAllLines(perfFile).count { it.isNotBlank() } < count) delay(20.milliseconds)
    }

    private fun provider(baseUrl: String) = TestResponsesProvider(
        tuning = ProviderTuning(
            name = ProviderName(key = "codex", label = "claudex"),
            catalog = ModelCatalog(
                discoveryPrefix = "claude-codex--",
                models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                defaultContextWindow = 272_000,
            ),
            pinnedModel = "gpt-5.6-sol",
            auth = LeftRowAuth(),
            locations = ProviderLocations(baseUrl = baseUrl),
            watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
        ),
        reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
    )
}
