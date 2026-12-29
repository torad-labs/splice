package splice.head.perf

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.OutcomeTag
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfRecorder
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfStamp
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class RequestEvidenceStoreTest {
    @Test
    fun `stored terminal and late usage join by stable request without changing completion time`(
        @TempDir directory: Path,
    ) {
        var now = 0L
        val wall = WallClock { 60_000L + now }
        val store = RequestEvidenceFiles(directory, clock = wall).forHead("test")
        val recorder =
            PerfRecorder(PerfIdentity("test", "build", "version", "config"), store, ElapsedClock { now }, wall)
        val request = recorder.request(PerfScope(head = "test"), 0L, wall())
        request.update(request.scope, request.links.copy(sessionId = "session"))
        val attempt = request.attempt("sse")
        val tool = request.tool()
        tool.observe(PerfEventKind.TOOL_PHASE, mapOf("tool_buffered_bytes" to 512.0))
        now = 10
        request.finish(OutcomeTag.CLIENT_ABORT.wire)
        attempt.finish("good")
        tool.finish("cancelled")
        now = 70_000
        request.usage(mapOf("input_tokens" to 100.0, "missing_usage" to 0.0))
        awaitEvidenceWrites(directory, store)
        val rows = observations(directory)
        val terminal = rows.single { it.kind == PerfEventKind.REQUEST_FINISHED }
        val usage = rows.single { it.kind == PerfEventKind.USAGE_RECORDED }
        val requestId = rows.single { it.kind == PerfEventKind.REQUEST_ARRIVED }.links.requestId
        assertFalse(requestId.isNullOrBlank(), "a missing id would join every row to every other")
        assertEquals(requestId, terminal.links.requestId)
        assertEquals(requestId, usage.links.requestId)
        assertEquals("session", terminal.links.sessionId)
        assertFalse(attempt.links.attemptId.isNullOrBlank())
        for (kind in listOf(PerfEventKind.ATTEMPT_STARTED, PerfEventKind.ATTEMPT_FINISHED)) {
            val row = rows.single { it.kind == kind }
            assertEquals(requestId to attempt.links.attemptId, row.links.requestId to row.links.attemptId, "$kind")
        }
        assertFalse(tool.links.toolId.isNullOrBlank())
        for (kind in listOf(PerfEventKind.TOOL_STARTED, PerfEventKind.TOOL_PHASE, PerfEventKind.TOOL_FINISHED)) {
            val row = rows.single { it.kind == kind }
            assertEquals(requestId to tool.links.toolId, row.links.requestId to row.links.toolId, "$kind")
        }
        assertEquals(512.0, rows.single { it.kind == PerfEventKind.TOOL_PHASE }.values["tool_buffered_bytes"])
        assertEquals(60_010L, terminal.stamp.wallMs)
        assertEquals(terminal.stamp.wallMs, usage.stamp.wallMs)
        assertEquals(100.0, usage.values["input_tokens"])
        assertEquals(rows.size.toLong(), store.sink.status().written)
        assertEquals(0L, store.sink.status().pending)
    }

    @Test
    fun `shared evidence cap expires whole segments and records expiry for readers`(@TempDir directory: Path) {
        var now = 60_000L
        val wall = WallClock { now }
        val files = RequestEvidenceFiles(directory, clock = wall, maxBytes = 8_192L)
        val store = files.forHead("test")
        val recorder =
            PerfRecorder(PerfIdentity("test", "build", "version", "config"), store, ElapsedClock { now }, wall)
        repeat(40) { index ->
            val request = recorder.request(PerfScope(head = "test"), now, now)
            // Retention reads this clock on the shared file lane; settle before advancing it.
            awaitEvidenceWrites(directory, store, "request=$index kind=REQUEST_ARRIVED")
            now++
            request.finish(OutcomeTag.OK.wire)
            awaitEvidenceWrites(directory, store, "request=$index kind=REQUEST_FINISHED")
        }
        val status = store.sink.status()
        assertEquals(80L, status.observed)
        assertEquals(80L, status.enqueued)
        assertEquals(80L, status.written)
        assertEquals(0L, status.pending)
        assertEquals(0L, status.dropped)
        assertTrue(retention(directory).expiredSegments > 0)
        assertTrue(Files.list(directory).use { paths -> paths.mapToLong(Files::size).sum() } <= 8_192L)
        assertTrue(observations(directory).isNotEmpty())
        assertEquals(0L, store.sink.status().failed)
    }

    @Test
    fun `a restarted writer counts what the last one left toward the shared cap`(@TempDir directory: Path) {
        listOf("before", "after").forEach { boot ->
            RequestEvidenceFiles(directory, maxBytes = METADATA_BYTES + ONE_WRITER_BYTES).use { files ->
                record(directory, files, "test", (1..20).map { "$boot-$it" })
            }
        }
        assertEquals((1..20).map { "after-$it" }, observations(directory).map { it.stamp.observationId })
        assertEquals(1L, retention(directory).expiredSegments)
    }

    @Test
    fun `the segment written longest ago expires first, not the one started first`(@TempDir directory: Path) {
        val files = RequestEvidenceFiles(directory, maxBytes = METADATA_BYTES + ONE_WRITER_BYTES)
        record(directory, files, "steady", listOf("steady-0"))
        record(directory, files, "quiet", listOf("quiet-1", "quiet-2"))
        val last = (1..40).first { index ->
            record(directory, files, "steady", listOf("steady-$index"))
            retention(directory).expiredSegments > 0
        }
        assertEquals((0..last).map { "steady-$it" }, observations(directory).map { it.stamp.observationId })
    }

    @Test
    fun `a segment someone else deleted costs the writer no line`(@TempDir directory: Path) {
        val files = RequestEvidenceFiles(directory, maxBytes = METADATA_BYTES + ONE_WRITER_BYTES)
        record(directory, files, "gone", listOf("gone"))
        record(directory, files, "kept", listOf("kept-0"))
        Files.list(directory).use { paths ->
            paths.filter { RequestEvidenceFormat.headOf(it.fileName.toString()) == "gone" }.forEach(Files::delete)
        }
        record(directory, files, "kept", (1..40).map { "kept-$it" })
        assertTrue(observations(directory).any { it.stamp.observationId == "kept-40" })
    }

    @Test
    fun `lines a retiring writer still finishes count toward the cap from the next checkpoint`(
        @TempDir directory: Path,
    ) {
        val retiring = RequestEvidenceFiles(directory)
        val maxBytes = METADATA_BYTES + RequestEvidenceProofFormat.MAX_BYTES + ONE_WRITER_BYTES
        RequestEvidenceFiles(directory, maxBytes = maxBytes).use { files ->
            assertTrue(files.startCoverage("test", "boot"))
            record(directory, files, "test", listOf("first"))
            record(directory, retiring, "retiring", (1..20).map { "retiring-$it" })
            assertTrue(files.checkpointCoverage())
            record(directory, files, "test", (1..20).map { "next-$it" })
        }
        assertEquals(
            listOf("first") + (1..20).map { "next-$it" },
            observations(directory).map { it.stamp.observationId },
        )
    }

    @Test
    fun `an expired segment takes only its own stretch of its head out of coverage`(@TempDir directory: Path) {
        var now = 1_000L
        val maxBytes = METADATA_BYTES + RequestEvidenceProofFormat.MAX_BYTES + ONE_WRITER_BYTES
        val wall = WallClock { now }
        val elapsed = ElapsedClock { now }
        RequestEvidenceFiles(directory, clock = wall, maxBytes = maxBytes, elapsed = elapsed).use { files ->
            assertTrue(files.startCoverage("test", "before"))
            record(directory, files, "test", (1..10).map { "before-$it" })
            // Expiry goes by when the file was last written, which knows nothing of this clock.
            Files.setLastModifiedTime(segments(directory).single(), FileTime.fromMillis(500L))
            now = 2_000L
            assertTrue(files.stopCoverage("test"))
            assertTrue(AsyncFileIo.awaitDirectory(directory, timeoutMs = EVIDENCE_WRITE_SETTLE_TIMEOUT_MS))
        }
        now = 3_000L
        RequestEvidenceFiles(directory, clock = wall, maxBytes = maxBytes, elapsed = elapsed).use { files ->
            assertTrue(files.startCoverage("test", "after"))
            now = 4_000L
            assertTrue(
                (1..40).any { index ->
                    record(directory, files, "test", listOf("after-$index"))
                    retention(directory).expiredSegments > 0
                },
            )
            now = 5_000L
            assertTrue(files.checkpointCoverage())
            assertTrue(AsyncFileIo.awaitDirectory(directory, timeoutMs = EVIDENCE_WRITE_SETTLE_TIMEOUT_MS))
        }
        val coverage = directory.resolve(RequestEvidenceProofFormat.COVERAGE_FILE)
        val proof = RequestEvidenceProofFormat.decode(Files.readAllBytes(coverage))
        assertEquals(
            listOf(
                RequestEvidenceInterval("test", "before", 1_500L, 2_000L),
                RequestEvidenceInterval("test", "after", 3_000L, 5_000L),
            ),
            proof.intervals,
        )
        assertEquals(mapOf("test" to 1L), proof.retentionEpochs)
        assertEquals(emptyMap<String, Long>(), proof.lossEpochs)
    }

    private fun record(directory: Path, files: RequestEvidenceFiles, head: String, ids: List<String>) {
        val store = files.forHead(head)
        ids.forEach { id ->
            val event = PerfObservation(
                PerfStamp(id, PerfIdentity("test", "build", "version", "config"), 1L, 1L),
                PerfScope(head = head),
                PerfEventKind.REQUEST_ARRIVED,
                links = PerfLinks(requestId = "request"),
            )
            assertTrue(store.record(event))
        }
        awaitEvidenceWrites(directory, store, "ids=$ids")
        assertEquals(0L, store.sink.status().failed)
    }

    private fun retention(directory: Path): RequestEvidenceRetention =
        Json.decodeFromString(Files.readString(directory.resolve(RequestEvidenceFormat.RETENTION_FILE)))

    private fun awaitEvidenceWrites(directory: Path, store: RequestEvidenceStore, stage: String = "complete") {
        // Each append persists retention metadata before its directory-scoped write completes.
        val started = MonoClock.nowMs()
        // The file lane is process-wide and shared by other tests; leave headroom for unrelated
        // accepted writes queued ahead of this fixture while still bounding the wait.
        assertTrue(AsyncFileIo.awaitDirectory(directory, timeoutMs = EVIDENCE_WRITE_SETTLE_TIMEOUT_MS)) {
            "Evidence writes did not settle: stage=$stage elapsed_ms=${MonoClock.nowMs() - started} " +
                "interrupted=${Thread.currentThread().isInterrupted} sink=${store.sink.status()}, " +
                "lane=${AsyncFileIo.workSnapshot}"
        }
    }

    private fun observations(directory: Path): List<PerfObservation> = segments(directory)
        .flatMap { file -> Files.readAllLines(file).map { Json.decodeFromString<PerfObservation>(it) } }

    private fun segments(directory: Path): List<Path> = Files.list(directory).use { paths ->
        paths.filter { RequestEvidenceFormat.isSegment(it.fileName.toString()) }.toList()
    }

    private companion object {
        const val EVIDENCE_WRITE_SETTLE_TIMEOUT_MS: Long = 30_000L

        // What the store sets aside for retention.json.
        const val METADATA_BYTES: Long = 4_096L

        // Room for the twenty-one lines one writer leaves in these tests, not for two writers' lines.
        const val ONE_WRITER_BYTES: Long = 7_168L
    }
}
