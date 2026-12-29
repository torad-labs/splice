// What a session cost is that session's own. Splice prints the first 8 characters of a session's id as its tag, and
// two sessions can share one: a UUIDv7 begins with the time, so sessions started within about a minute of each other
// do. The running totals were kept under the tag, so each such session read the other's cost as its own, both for
// turns a head counted as they ended and for turns a retired head left for the next daemon to count.
package splice.head.usage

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
import splice.core.perf.PerfSessionTotal
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadServer
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.perf.PerfStats
import splice.head.perf.SessionTotals
import splice.head.scripted.ClientReader
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

private const val MODEL = "scripted-model"

// Two sessions that started in the same minute, and one that did not.
private const val FIRST = "019b6a10-1c2d-7e5f-8a9b-0c1d2e3f4a5b"
private const val SECOND = "019b6a10-9f8e-7d6c-8b5a-4f3e2d1c0b9a"
private const val OTHER = "019b7f42-0a1b-7c2d-8e3f-5a6b7c8d9e0f"

private object ScriptedLogin : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("scripted-token", "scripted-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "scripted")
}

class SharedTagTotalsTest {
    @TempDir
    lateinit var tmp: Path

    private val file by lazy { tmp.resolve("scripted-session-totals.json") }

    /** One daemon's life: a head over the provider, one turn for each of [sessions] in order, and its stop, which
     *  closes the totals file. A [retired] daemon has handed its books over, so it leaves its turns to the next. */
    private suspend fun ScriptedHeads.daemon(vararg sessions: String, retired: Boolean = false) {
        provider.start()
        provider.script(reply { responsesAnswer("Done.") })
        val books = PerfStats(tmp.resolve("scripted-perf.jsonl"), totals = SessionTotals(file, TurnPrice(null)))
        if (retired) books.retired.retire()
        val deps = headDeps(tmp)
        val head = HeadServer(
            TestResponsesProvider(
                ProviderTuning(
                    name = ProviderName(key = "scripted", label = "scripted"),
                    catalog = ModelCatalog(
                        discoveryPrefix = "claude-scripted--",
                        models = listOf(ModelEntry(MODEL, "Scripted", contextWindow = 200_000)),
                        defaultContextWindow = 200_000,
                    ),
                    pinnedModel = MODEL,
                    auth = ScriptedLogin,
                    locations = ProviderLocations(baseUrl = provider.baseUrl),
                    watchdog = WatchdogBudget(30.seconds, 30.seconds, 30.seconds),
                ),
                ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
            listenPort = 0,
            deps = deps.copy(stores = deps.stores.copy(perfStats = books)),
        )
        head.start()
        try {
            awaitListening(head.port)
            ClientReader(head.port, "claude-scripted--$MODEL").use { client ->
                sessions.forEach { session ->
                    val answer = client.send(ClientRequest(session = session))
                    assertTrue(answer.completed, answer.describe())
                }
            }
        } finally {
            head.stop()
        }
    }

    /** [session]'s total as the next daemon reads it from the file. */
    private fun totalOf(session: String): PerfSessionTotal? = SessionTotals(file, TurnPrice(null)).totalFor(session)

    private fun turnsOf(session: String): Long? = totalOf(session)?.models?.values?.sumOf { it.turns }

    @Test
    fun `two sessions that share a tag each count their own turns`() = runTest {
        withScriptedHeads(tmp) {
            daemon(FIRST, SECOND, FIRST)

            assertEquals(2L, turnsOf(FIRST))
            assertEquals(1L, turnsOf(SECOND))
        }
    }

    @Test
    fun `turns a retired head left are counted to their own session when two share a tag`() = runTest {
        withScriptedHeads(tmp) {
            daemon(FIRST, SECOND, FIRST, retired = true)
            assertEquals(null, turnsOf(FIRST), "a retired head counts nothing itself")

            // The next daemon counts what was left when a turn of its own ends.
            daemon(OTHER)

            assertEquals(2L, turnsOf(FIRST))
            assertEquals(1L, turnsOf(SECOND))
            assertEquals(1L, turnsOf(OTHER))
        }
    }

    @Test
    fun `a total an older splice kept under the tag goes on with the session that is counted next`() = runTest {
        val last = System.currentTimeMillis() - 60_000
        Files.writeString(
            file,
            """{"clean":true,"since":1000,"sessions":[{"session":"${FIRST.take(8)}","from":1000,"last":$last,""" +
                """"models":{"$MODEL":{"turns":5,"in_tokens":60,"cached_tokens":0,"cache_write_tokens":0,""" +
                """"out_tokens":25,"cost_usd":0.5,"unpriced_turns":0}}}]}""",
        )
        assertEquals(5L, turnsOf(FIRST), "the older file still reads")

        withScriptedHeads(tmp) {
            daemon(FIRST, SECOND)

            assertEquals(6L, turnsOf(FIRST), "the session keeps what it had already cost")
            val second = checkNotNull(totalOf(SECOND))
            assertEquals(1L, turnsOf(SECOND))
            assertTrue(
                second.fromMs > last,
                "the old total may hold rows of the second session, so its own claims none of them: ${second.fromMs}",
            )
        }
    }
}
