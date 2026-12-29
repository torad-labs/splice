// A window of forever has no last hour, so the hourly file has no largest size. The load used to refuse a file
// over 4 MiB as corrupt: a head that had kept every hour for long enough wrote one, and its next start set its own
// history aside and began from nothing.
package splice.head.usage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.TurnPrice
import splice.core.perf.HistoryWindow
import splice.core.perf.KeptHistory
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.MockChatGptUpstream
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.headStores
import splice.storage.io.AsyncFileIo
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val HOUR_MS = 3_600_000L

/** Hours enough to pass the size the load used to refuse, at the size a busy head writes an hour. */
private const val KEPT_HOURS = 16_000
private const val OLD_CAP_BYTES = 4L * 1024 * 1024

private class LongHistoryAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-test", "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

class EconomicsLongHistoryTest {
    private val forever = KeptHistory { HistoryWindow(null) }

    private fun store(file: Path) = EconomicsStore(file, TurnPrice(null), kept = forever)

    /** One busy hour, with the digits a real one carries. */
    private fun busyHour(index: Int) = EconomicsBucket(
        hour = (index + 1) * HOUR_MS,
        counts = EconomicsTurnCounts(turns = 137L + index, localSteps = 12, unreportedUsageTurns = 3),
        tokens = BucketTokens(
            inTokens = 48_113_907L + index,
            cachedTokens = 44_002_113,
            cacheWriteTokens = 1_907_554,
            outTokens = 612_448,
        ),
        bytes = BucketBytes(reqBytes = 91_447_210, upstreamBytes = 88_310_006),
        tools = BucketTools(toolsEager = 4_110, toolsDeferred = 9_775, deferralTurns = 131),
        rateLimited = 2,
        cost = BucketCost(costUsd = 41.337915, unpricedTurns = 4, planValueUsd = 17.250441),
    )

    @Test
    fun `a head that kept every hour still has them all after a restart and its next turn`(
        @TempDir tmp: Path,
    ) = runTest {
        val file = tmp.resolve("economics.json")
        val kept = List(KEPT_HOURS, ::busyHour)
        store(file).backfill(kept)
        assertTrue(Files.size(file) > OLD_CAP_BYTES, "the file the head wrote is ${Files.size(file)} bytes")

        val mock = MockChatGptUpstream()
        val head = HeadServer(
            provider = TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "codex", label = "claudex"),
                    catalog = ModelCatalog(
                        discoveryPrefix = "claude-codex--",
                        models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
                        defaultContextWindow = 272_000,
                    ),
                    pinnedModel = "gpt-5.6-sol",
                    auth = LongHistoryAuth(),
                    locations = ProviderLocations(baseUrl = mock.baseUrl),
                    watchdog = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
                    loginCommand = "claudex login",
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(tmp).copy(stores = headStores(tmp, economics = store(file))),
        )
        val client = HttpClient(CIO) { engine { requestTimeout = 0 } }
        head.start()
        try {
            awaitListening(head.port)
            client.post("http://127.0.0.1:${head.port}/v1/messages") {
                bearerAuth("test-inference-token")
                header("Content-Type", "application/json")
                setBody(
                    """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":8000,
                        "system":"You are a test. SCENARIO:basic",
                        "messages":[{"role":"user","content":"go"}]}""",
                )
            }.bodyAsText()
            assertTrue(AsyncFileIo.drain(), "the turn's hour is counted before the head stops")
        } finally {
            head.stop()
            client.close()
            mock.stop()
        }

        val afterRestart = store(file).read()
        assertEquals(KEPT_HOURS + 1, afterRestart.size, "every kept hour, and the hour of the turn just served")
        assertEquals(kept, afterRestart.take(KEPT_HOURS), "the kept hours are the ones the head wrote")
        assertEquals(1, afterRestart.last().turns, "the turn served after the restart is in its own hour")
        val setAside = Files.list(tmp).use { names ->
            names.map { it.fileName.toString() }.filter { ".unreadable-" in it }.toList()
        }
        assertEquals(emptyList<String>(), setAside, "a history the head wrote is not set aside as unreadable")
    }
}
