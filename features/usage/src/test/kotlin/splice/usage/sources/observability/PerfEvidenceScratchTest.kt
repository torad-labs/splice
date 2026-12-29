package splice.usage.sources.observability

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.head.perf.RequestEvidenceFormat
import splice.head.perf.RequestEvidenceRetention
import splice.storage.io.AsyncFileIo
import splice.storage.io.PerfWorkBudget
import splice.usage.perf.history.PerfEvidenceCursorRequest
import splice.usage.perf.history.PerfObservationConsumer
import splice.usage.testing.CursorFixture
import splice.usage.testing.WorkBudgetMark
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

class PerfEvidenceScratchTest {
    @TempDir
    lateinit var root: Path

    @AfterEach
    fun releaseCursorSweeps() {
        CursorFixture.closeRoot(root)
    }

    @Test
    fun `event cursor pairs also stop at capacity without blocking their existing continuation`() {
        StreamingEvidenceFixture(root).use { fixture ->
            fixture.seed(2)
            // Event exports require an explicitly loss-accounted retained population, separate from coverage proof.
            // Match the existing event-export fixture after seed has drained the real writer.
            Files.writeString(
                root.resolve("evidence").resolve(RequestEvidenceFormat.RETENTION_FILE),
                Json.encodeToString(RequestEvidenceRetention(lossAccountingComplete = true)),
            )
            val source = fixture.evidence()
            val request = PerfEvidenceCursorRequest(fixture.evidenceQuery(), pageSize = 5)
            var token: String? = null
            repeat(64) { index ->
                source.page(request).use { page ->
                    assertEquals("complete", JsonScalars.str(page.metadata, "status")) {
                        "stage=event_cursor_first_page ordinal=${index + 1} " +
                            "read_errors=${page.metadata["read_errors"]} " +
                            "malformed_rows=${page.metadata["malformed_rows"]} " +
                            "known_matching_events=${page.metadata["known_matching_events"]} " +
                            "rows=${page.observations.size} io=${AsyncFileIo.workSnapshot} " +
                            "work_budget=${PerfWorkBudget.snapshot()}"
                    }
                    assertEquals(5, page.observations.size)
                    token = requireNotNull(page.nextCursor)
                }
            }
            source.page(request).use { page ->
                assertEquals("incomplete", JsonScalars.str(page.metadata, "status"))
                assertTrue(page.metadata.toString().contains("cursor_inventory_limit"))
            }
            source.page(request.copy(cursor = requireNotNull(token))).use { page ->
                assertEquals("complete", JsonScalars.str(page.metadata, "status"))
                assertEquals(5, page.observations.size)
            }
            source.consume(fixture.evidenceQuery(), PerfObservationConsumer { true }).use { read ->
                assertTrue(read.complete, read.coverage.issues.toString())
            }
        }
    }

    @Test
    fun `a full scratch fallback reports incomplete instead of a complete partial population`() {
        StreamingEvidenceFixture(root).use { fixture ->
            fixture.seed(411)
            overfull(root)
            val result = fixture.service().use { it.summary(fixture.query()) }
            try {
                assertEquals("false", JsonScalars.str(result.getValue("coverage").jsonObject, "complete"))
                assertEquals("0", JsonScalars.str(result.getValue("coverage").jsonObject, "observed_ms"))
                assertTrue(result.toString().contains("evidence_memory_limit"))
                assertEquals(
                    "insufficient_evidence",
                    JsonScalars.str(result.getValue("comparison").jsonObject, "status"),
                )
            } finally {
                PerfWorkBudget.release(result)
            }
        }
    }

    @Test
    fun `fallback preserves conflicting identities and consumer refusals`() {
        StreamingEvidenceFixture(root).use { fixture ->
            fixture.seed(2)
            overfull(root)
            fixture.evidence().consume(fixture.evidenceQuery(), PerfObservationConsumer { false }).use { read ->
                assertFalse(read.complete)
                assertEquals(0L, read.coverage.observedMs)
                assertTrue(read.coverage.issues.any { it.code == "evidence_consumer_limit" })
            }
            fixture.conflict()
            val result = fixture.service().use { it.summary(fixture.query()) }
            try {
                assertEquals("false", JsonScalars.str(result.getValue("coverage").jsonObject, "complete"))
                assertTrue(result.toString().contains("evidence_duplicate_conflict"))
            } finally {
                PerfWorkBudget.release(result)
            }
        }
    }

    @Test
    fun `cancelled fallback releases its lease and a subsequent real read remains complete`() {
        StreamingEvidenceFixture(root).use { fixture ->
            fixture.seed(2)
            full(root)
            val source = fixture.evidence()
            val budget = WorkBudgetMark()
            assertThrows(CancellationException::class.java) {
                source.consume(fixture.evidenceQuery(), PerfObservationConsumer { throw CancellationException("stop") })
            }
            budget.assertGivenBack()
            source.consume(fixture.evidenceQuery(), PerfObservationConsumer { true }).use { read ->
                assertTrue(read.complete, read.coverage.issues.toString())
                assertEquals(200L, read.coverage.observedMs)
            }
        }
    }

    private fun overfull(root: Path) {
        val directory = Files.createDirectories(root.resolve("old.jsonl-cursors"))
        repeat(130) { Files.writeString(directory.resolve("${UUID.randomUUID()}.idx"), "unexpired") }
    }

    /** As many live cursor files as one folder may hold, so the read's own scratch table has no place there. */
    private fun full(root: Path) {
        val directory = Files.createDirectories(root.resolve("evidence-cursors"))
        repeat(128) { Files.writeString(directory.resolve("${UUID.randomUUID()}.idx"), "unexpired") }
    }
}
