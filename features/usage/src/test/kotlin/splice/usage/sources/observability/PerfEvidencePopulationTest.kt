package splice.usage.sources.observability

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfStamp
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.head.perf.RequestEvidenceFiles
import splice.head.perf.RequestEvidenceFormat
import splice.storage.io.AsyncFileIo
import splice.usage.perf.history.PerfEvidenceCoverageSource
import splice.usage.perf.history.PerfEvidenceQuery
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Which bytes an evidence answer is read from, and what is left when reading them goes wrong. */
class PerfEvidencePopulationTest {
    private val clock = WallClock { UNTIL }

    @Test
    fun `the scan deadline uses elapsed time and starts afresh for the next query`(@TempDir root: Path) {
        StreamingEvidenceFixture(root).use { it.seed(2) }
        var elapsedMs = 0L
        var atOpen = 10_000L
        val faults = object : DiskFaults() {
            override fun opened(file: Path) {
                if (segment(file)) elapsedMs = atOpen
            }
        }
        val directory = FaultyDisk(faults).path(root.resolve("evidence"))
        val source = PerfEvidenceFileSource(directory, clock, elapsed = ElapsedClock { elapsedMs })
        val route = PerfQueryRoute(PerfStores(), UNTIL)

        assertEquals("2", completions(summary(source)))
        atOpen += 10_001L
        val expired = summary(source)
        assertTrue("cursor_work_limit" in route.issues(expired), expired.toString())
        assertEquals("partial", JsonScalars.str(expired, "status"))

        val next = summary(source)
        assertFalse("cursor_work_limit" in route.issues(next), next.toString())
        assertEquals("2", completions(next), next.toString())

        val query = PerfEvidenceQuery(FROM, UNTIL, "test")
        atOpen += 10_001L
        source.read(query).use { read ->
            assertTrue(read.coverage.issues.any { it.code == "cursor_work_limit" })
        }
        atOpen += 10_000L
        source.read(query).use { read ->
            assertFalse(read.coverage.issues.any { it.code == "cursor_work_limit" })
            assertEquals(2, read.observations.count { it.kind == PerfEventKind.REQUEST_FINISHED })
        }
    }

    @Test
    fun `a segment replaced after its proof was checked is still answered from the checked bytes`(@TempDir root: Path) {
        StreamingEvidenceFixture(root).use { it.seed(2) }
        val faults = object : DiskFaults() {
            var replaced = false

            override fun opened(file: Path) {
                if (replaced || !segment(file)) return
                replaced = true
                val checked = Files.readString(file)
                val other = checked.replace("\"kind\":\"REQUEST_FINISHED\"", "\"kind\":\"ATTEMPT_FINISHED\"")
                assertNotEquals(checked, other)
                assertEquals(checked.length, other.length)
                val staged = Files.writeString(root.resolve("staged"), other)
                Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val source = PerfEvidenceFileSource(FaultyDisk(faults).path(root.resolve("evidence")), clock)

        val reply = summary(source)

        assertTrue(faults.replaced)
        assertEquals("2", completions(reply), reply.toString())
    }

    @Test
    fun `a read whose files fail to close does not leave evidence busy for the next question`(@TempDir root: Path) {
        StreamingEvidenceFixture(root).use { it.seed(2) }
        val faults = object : DiskFaults() {
            var failing = true

            override fun closed(file: Path) {
                if (failing && segment(file)) throw IOException("the disk failed on close")
            }
        }
        val directory = FaultyDisk(faults).path(root.resolve("evidence"))
        val source = PerfEvidenceFileSource(directory, clock, coverage = PerfEvidenceCoverageSource { null })
        assertThrows(IOException::class.java) { source.read(PerfEvidenceQuery(FROM, UNTIL, "test")) }
        faults.failing = false

        val reply = summary(source)

        assertFalse("evidence_query_busy" in PerfQueryRoute(PerfStores(), UNTIL).issues(reply), reply.toString())
        assertEquals("2", completions(reply), reply.toString())
    }

    @Test
    fun `two versions of one event conflict in a read as in the summary when only one is inside the period`(
        @TempDir root: Path,
    ) {
        val directory = root.resolve("evidence")
        val before = event(FROM - 1)
        RequestEvidenceFiles(directory, clock = clock).use { files ->
            assertTrue(files.forHead("test").record(before))
            assertTrue(AsyncFileIo.awaitDirectory(directory))
        }
        val file = Files.newDirectoryStream(directory).use { files -> files.first(::segment) }
        Files.writeString(file, Json.encodeToString(event(FROM + 1)) + "\n", StandardOpenOption.APPEND)
        val source = PerfEvidenceFileSource(directory, clock)

        val reported = PerfQueryRoute(PerfStores(), UNTIL).issues(summary(source))
        assertTrue("evidence_duplicate_conflict" in reported, reported.toString())
        source.read(PerfEvidenceQuery(FROM, UNTIL, "test")).use { read ->
            val codes = read.coverage.issues.map { it.code }
            assertTrue("evidence_duplicate_conflict" in codes, codes.toString())
            assertEquals(emptyList<PerfObservation>(), read.observations, "neither version is known to be true")
        }
    }

    private fun summary(source: PerfEvidenceFileSource): JsonObject =
        PerfQueryRoute(PerfStores(evidence = source), UNTIL)
            .ask("/api/perf/summary?contract=1&source=evidence&head=test&from=$FROM&until=$UNTIL")

    private fun completions(reply: JsonObject): String? =
        JsonScalars.str(reply.getValue("counts").jsonObject, "known_completions")

    private fun segment(file: Path): Boolean = RequestEvidenceFormat.isSegment(file.fileName.toString())

    private fun event(wallMs: Long): PerfObservation = PerfObservation(
        PerfStamp("same-id", PerfIdentity("boot", "build", "1", "config"), wallMs, wallMs),
        PerfScope(head = "test"),
        PerfEventKind.REQUEST_ARRIVED,
        links = PerfLinks(requestId = "request"),
    )
}

// The two requests StreamingEvidenceFixture.seed(2) writes lie in this period.
private const val FROM = 1_000L
private const val UNTIL = 1_200L
