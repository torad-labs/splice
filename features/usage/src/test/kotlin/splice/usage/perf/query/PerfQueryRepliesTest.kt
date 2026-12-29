package splice.usage.perf.query

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfAggregatePoint
import splice.core.perf.observation.PerfAggregateSnapshot
import splice.core.perf.observation.PerfCoverage
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfHistory
import splice.core.perf.observation.PerfHistoryRead
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfIssue
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfSinkStatus
import splice.core.perf.observation.PerfStamp
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.head.perf.RequestEvidenceFiles
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceRetention
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.history.PerfEvidenceSource
import splice.usage.sources.PerfRowsFileSource
import splice.usage.sources.observability.PerfEvidenceFileSource
import splice.usage.sources.observability.cursor.PerfCursorPruning
import java.nio.file.Files
import java.nio.file.Path

/** What a performance query answers over HTTP, over the files and the live recorder it reads. */
class PerfQueryRepliesTest {
    @TempDir
    lateinit var root: Path

    private val identity = PerfIdentity("boot", "build", "1", "config")
    private val sources = Sources()

    @AfterEach
    fun release() {
        sources.service.close()
        PerfCursorPruning.closeRoot(root)
    }

    @Test
    fun `a query without compactions keeps the rows written before rows said which they were`() {
        sources.rows = rowsFile(
            """{"ts":10,"model":"m","outcome":"ok"}""",
            """{"ts":20,"model":"m","outcome":"ok","compact":false}""",
            """{"ts":30,"model":"m","outcome":"ok","compact":true}""",
        )

        assertEquals("2", legacyRows("false"))
        assertEquals("1", legacyRows("true"))
    }

    @Test
    fun `rows exported for an account no name can be read for are not called complete`() {
        sources.rows = rowsFile(
            """{"ts":10,"model":"m","outcome":"ok","account":"old-name"}""",
            """{"ts":20,"model":"m","outcome":"ok","account":"old-name"}""",
        )

        val none = ask("rows", "account" to "ref")
        assertEquals("0", JsonScalars.str(none, "total_matching"))
        assertUnmapped(none)

        val first = ask("rows", "account" to "old-name", "page_size" to "1")
        assertEquals("2", JsonScalars.str(first, "total_matching"))
        // The names can be read again, but the rows of this export were chosen without them.
        sources.names = HeadAccountNames { null }
        val last = ask("rows", "account" to "old-name", "page_size" to "1", "cursor" to cursor(first))
        assertNull(JsonScalars.str(last, "next_cursor"))
        assertUnmapped(last)

        val named = ask("rows", "account" to "old-name")
        assertEquals("ok", JsonScalars.str(named, "status"))
        assertEquals("true", JsonScalars.str(named, "export_complete"))
    }

    @Test
    fun `observations exported for an account no name can be read for are not called complete`() {
        sources.evidence = evidenceFiles()

        val none = ask("observations", "account" to "ref")
        assertEquals(0, none.getValue("observations").jsonArray.size)
        assertUnmapped(none)

        val first = ask("observations", "account" to "old-name", "page_size" to "1")
        sources.names = HeadAccountNames { null }
        val last = ask("observations", "account" to "old-name", "page_size" to "1", "cursor" to cursor(first))
        assertEquals(listOf("second"), last.getValue("record_ids").jsonArray.map { JsonScalars.str(it) })
        assertUnmapped(last)

        val named = ask("observations", "account" to "old-name")
        assertEquals("ok", JsonScalars.str(named, "status"))
        assertEquals("true", JsonScalars.str(named, "export_complete"))
    }

    @Test
    fun `a series that was too long is read again when it is asked again`() {
        // 3,000 models of about 220 characters an entry pass the reply's 523,776 characters.
        sources.live = snapshot((0 until 3_000).map { "model-$it" })
        val long = ask("series", "source" to "live", "until" to "60000")
        assertEquals("result_limit", JsonScalars.str(long.getValue("error").jsonObject, "code"))

        sources.live = snapshot(listOf("only"))
        val short = ask("series", "source" to "live", "until" to "60000")

        val entry = short.getValue("series").jsonArray.single().jsonObject
        assertEquals("only", JsonScalars.str(entry.getValue("scope").jsonObject, "model"))
    }

    // The daemon restarted partway through the minute at 60,000: its file holds what the earlier boot observed in it.
    @Test
    fun `a period is not complete when the file of the minute the daemon restarted in cannot be read`() {
        sources.live = snapshot(listOf("m"), 60_000)
        sources.sharedMinute = listOf(PerfIssue("history_read_error", "aggregate_history"))

        listOf("0", "60000").forEach { from ->
            val aggregates = aggregates(from)
            assertEquals("false", JsonScalars.str(aggregates, "complete"), "from $from")
            assertTrue("history_read_error" in codes(aggregates), "from $from: $aggregates")
        }

        // A minute with no file yet is a gap in the files alone: the live recorder answers for it.
        sources.sharedMinute = listOf(PerfIssue("coverage_gap", "aggregate_history"))
        listOf("0", "60000").forEach { from ->
            assertEquals("true", JsonScalars.str(aggregates(from), "complete"), "from $from")
        }
    }

    private fun legacyRows(compact: String): String? {
        val legacy = ask("summary", "source" to "legacy", "compact" to compact).getValue("legacy").jsonObject
        return JsonScalars.str(legacy.getValue("h").jsonObject, "row_count")
    }

    private fun assertUnmapped(reply: JsonObject) {
        assertEquals("partial", JsonScalars.str(reply, "status"))
        assertEquals("false", JsonScalars.str(reply, "export_complete"))
        assertEquals(listOf("account_alias_mapping_unavailable"), codes(reply.getValue("coverage").jsonObject))
    }

    private fun codes(coverage: JsonObject): List<String?> =
        coverage.getValue("issues").jsonArray.map { JsonScalars.str(it.jsonObject, "code") }

    private fun cursor(page: JsonObject): String = checkNotNull(JsonScalars.str(page, "next_cursor"))

    private fun aggregates(from: String): JsonObject =
        ask("summary", "from" to from, "until" to "120000").getValue("population_coverage").jsonObject
            .getValue("aggregate_event_time_scope").jsonObject

    private fun ask(operation: String, vararg selectors: Pair<String, String>): JsonObject {
        var reply = JsonObject(emptyMap())
        testApplication {
            application {
                routing {
                    get("/api/perf/$operation") {
                        val asked = call.request.queryParameters.entries().associate { it.key to it.value.single() }
                        val answer = PerfQueryHttp.evaluate(asked, sources.service, operation, NOW)
                        try { call.respondText(answer.toString()) } finally { PerfWorkBudget.release(answer) }
                    }
                }
            }
            val body = client.get("/api/perf/$operation") {
                (mapOf("contract" to "1", "from" to "0", "until" to "$NOW") + selectors)
                    .forEach { (name, value) -> parameter(name, value) }
            }.bodyAsText()
            reply = Json.parseToJsonElement(body).jsonObject
        }
        return reply
    }

    private fun rowsFile(vararg lines: String): PerfRowsFileSource {
        val file = root.resolve("h-perf.jsonl")
        Files.writeString(file, lines.joinToString("") { "$it\n" })
        return PerfRowsFileSource(file)
    }

    private fun evidenceFiles(): PerfEvidenceFileSource {
        val directory = root.resolve("evidence")
        val clock = WallClock { NOW }
        val writer = RequestEvidenceFiles(directory, clock = clock).forHead("h")
        listOf("first", "second").forEach { id ->
            val links = PerfLinks(requestId = "request-$id", accountId = "old-name")
            val stamp = PerfStamp(id, identity, 500, 500)
            assertTrue(
                writer.record(
                    PerfObservation(stamp, PerfScope(head = "h"), PerfEventKind.REQUEST_ARRIVED, links = links),
                ),
            )
        }
        assertTrue(AsyncFileIo.awaitDirectory(directory))
        Files.writeString(
            directory.resolve(RequestEvidenceFormat.RETENTION_FILE),
            Json.encodeToString(RequestEvidenceRetention(lossAccountingComplete = true)),
        )
        return PerfEvidenceFileSource(directory, clock)
    }

    private fun snapshot(models: List<String>, from: Long = 0): PerfAggregateSnapshot = PerfAggregateSnapshot(
        identity,
        from,
        from + 60_000,
        models.map { model ->
            val scope = PerfScope(head = "h", model = model)
            PerfAggregatePoint("requests_finished", scope, from, from + 60_000, 1, 1.0, 1.0, 1.0)
        },
        PerfCoverage(from, from + 60_000, 60_000),
    )

    private inner class Sources : PerfQuerySources, PerfHistory {
        var rows: PerfRowsFileSource? = null
        var evidence: PerfEvidenceFileSource? = null
        var names: HeadAccountNames? = null
        var live: PerfAggregateSnapshot? = null

        /** What the files report of the one minute they share with the live recorder; null when no files are kept. */
        var sharedMinute: List<PerfIssue>? = null
        val service = PerfQueryService(this, clock = WallClock { NOW })

        override fun heads(): Set<String> = setOf("h")
        override fun rows(head: String): PerfRowsSource? = rows
        override fun evidence(): PerfEvidenceSource? = evidence
        override fun accountNames(head: String): HeadAccountNames? = names
        override fun live(): PerfAggregateSnapshot? = live
        override fun history(): PerfHistory? = takeIf { sharedMinute != null }
        override fun append(snapshot: PerfAggregateSnapshot): Boolean = false
        override fun status(): PerfSinkStatus = PerfSinkStatus("test", 0, 0, 0, 0, 0, 0, null, null)
        override fun read(fromMs: Long, untilMs: Long): PerfHistoryRead = if (fromMs == 60_000L) {
            PerfHistoryRead(emptyList(), PerfCoverage(fromMs, untilMs, 0, sharedMinute.orEmpty()), 60_000)
        } else {
            PerfHistoryRead(listOf(snapshot(listOf("m"))), PerfCoverage(fromMs, untilMs, untilMs - fromMs), 60_000)
        }
    }
}

private const val NOW = 1_000L
