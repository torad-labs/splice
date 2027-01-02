// NEW: a head's plan reading has two sources, the usage poll and the headers of each turn's answer, and they arrive on
// different threads. A poll that read the provider before a turn did, and was still naming its account when the turn's
// answer came, used to write its older reading over the turn's newer one on disk and in the history, while the head
// went on showing the newer one: the next start drew the plan as it stood before the turn. Read through a real head:
// the bars are the unified headers on the client's next answer, before and after a restart over the same file.
package splice.head.usage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import splice.core.usage.QuotaJson
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.quotaFor
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

private const val NOW_MS = 1_788_000_000_000L
private const val POLL_READ_MS = NOW_MS - 60_000L
private const val RESET_S = NOW_MS / 1_000L + 3_600L
private const val FIVE_HOURS_S = 18_000L
private const val ACCOUNT_REF = "0123abcd"
private const val FIVE_HOUR_USED = "anthropic-ratelimit-unified-5h-utilization"
private const val FIVE_HOUR_RESET = "anthropic-ratelimit-unified-5h-reset"
private const val WAIT_S = 30L
private const val MESSAGES_BODY =
    """{"model":"gpt-5.6-sol","max_tokens":64,"stream":true,"messages":[{"role":"user","content":"hello"}]}"""

/** A login whose account lookup stops on the [held] thread until [release]: where a slow usage poll stands. */
private class PollHeldLogin : RefreshableAuthProvider {
    val reached = CountDownLatch(1)
    val release = CountDownLatch(1)

    @Volatile var held: Thread? = null

    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-test", "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")

    override fun observedAccountRef(): String {
        if (Thread.currentThread() === held) {
            reached.countDown()
            release.await()
        }
        return ACCOUNT_REF
    }
}

class QuotaReadingOrderTest {
    private val client = HttpClient(CIO) {
        engine { requestTimeout = 0 }
        defaultRequest { bearerAuth("test-inference-token") }
    }
    private val login = PollHeldLogin()

    @Test
    fun `a poll's older reading kept after a turn's newer one replaces it nowhere, not even after a restart`(
        @TempDir tmp: Path,
    ) = runBlocking<Unit> {
        val time = VirtualTime(autoAdvance = true)
        val provider = ScriptedProvider(time)
        provider.start()
        // The first answer names the plan at 50%; the answers after it name no plan, so they change nothing.
        provider.script(
            reply {
                header(FIVE_HOUR_USED, "0.50")
                header(FIVE_HOUR_RESET, RESET_S.toString())
                responsesAnswer("first")
            },
            reply { responsesAnswer("later") },
        )
        val file = tmp.resolve("codex-quota.json")
        val quota = tracker(file)
        val first = head(tmp.resolve("first-run"), provider.baseUrl, quota)
        // The poll read 10% a minute before the turn's answer, and is still naming its account when that answer comes.
        val poll = thread(start = false, isDaemon = true, name = "usage-poll") {
            quota.record(QuotaSnapshot(fiveHour = QuotaWindow(10.0, RESET_S, FIVE_HOURS_S), updatedAt = POLL_READ_MS))
        }
        login.held = poll
        try {
            poll.start()
            assertTrue(login.reached.await(WAIT_S, TimeUnit.SECONDS), "the poll is naming its account")
            turn(first)
        } finally {
            login.release.countDown()
        }
        poll.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertFalse(poll.isAlive, "the poll finished")

        assertEquals("0.5000", turn(first), "the running head still draws the turn's newer reading")
        first.stop()
        val restarted = head(tmp.resolve("second-run"), provider.baseUrl, tracker(file))
        try {
            assertEquals("0.5000", turn(restarted), "a restart reads the newer reading from the file, not the poll's")
        } finally {
            restarted.stop()
            provider.stop()
            time.close()
            client.close()
        }
        assertEquals(listOf(50.0), historyOf(file), "the history holds the turn's reading and no older one after it")
    }

    private fun tracker(file: Path) = QuotaTracker(
        file,
        WallClock { NOW_MS },
        LogSink { },
        accounts = QuotaAccountFiles(file, "primary", login),
        history = QuotaHistory(file, "primary", LogSink { }),
    )

    private suspend fun head(dir: Path, baseUrl: String, quota: QuotaTracker): HeadServer {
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
                    auth = login,
                    locations = ProviderLocations(baseUrl = baseUrl),
                    watchdog = WatchdogBudget(WAIT_S.seconds, WAIT_S.seconds, WAIT_S.seconds),
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = headDeps(tmp = Files.createDirectories(dir)).copy(quotaBundle = quotaFor(quota, null)),
        )
        head.start()
        awaitListening(head.port)
        return head
    }

    /** One whole turn through [head]; the five-hour share its answer's headers name, read before the turn's own round. */
    private suspend fun turn(head: HeadServer): String? = withTimeout(WAIT_S.seconds) {
        val response = client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            setBody(MESSAGES_BODY)
        }
        val text = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, text.take(300))
        assertTrue(text.contains("message_stop"), text.take(300))
        response.headers[FIVE_HOUR_USED]
    }

    /** The five-hour share of each reading in the history beside [file], oldest first. */
    private fun historyOf(file: Path): List<Double?> =
        Files.readAllLines(file.resolveSibling("codex-quota-history.jsonl")).map { line ->
            val reading = Json.parseToJsonElement(line).jsonObject.getValue("reading")
            QuotaJson().decode(reading.toString())?.fiveHour?.usedPercent
        }
}
