package splice.usage.sources.observability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.PerfArchiveName
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfLinks
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfScope
import splice.core.perf.observation.PerfStamp
import splice.core.util.JsonScalars
import splice.core.util.WallClock
import splice.head.perf.RequestEvidenceFiles
import splice.storage.io.AsyncFileIo
import splice.usage.sources.PerfRowsFileSource
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** What a paged export says when it could not read everything, and how its pages are to be joined. */
class PerfCursorAnswerTest {
    private val clock = WallClock { UNTIL }

    @Test
    fun `a perf log that is not a file is reported instead of an empty export`(@TempDir root: Path) {
        assertEquals("empty", JsonScalars.str(rows(PerfRowsFileSource(root.resolve(LOG))), "status"), "no log yet")

        for (name in listOf(LOG, "$LOG.1")) {
            val state = Files.createDirectory(root.resolve("state-$name"))
            Files.createDirectory(state.resolve(name))
            val reply = rows(PerfRowsFileSource(state.resolve(LOG)))
            assertEquals(listOf("cursor_segment_not_regular"), readErrors(reply), "a folder at $name")
            assertNotEquals("empty", JsonScalars.str(reply, "status"))
        }
    }

    @Test
    fun `a log cut short while it is read is named as that and the rows before it stay`(@TempDir root: Path) {
        val row = "{\"ts\":1500,\"model\":\"test\",\"outcome\":\"ok\"}\n"
        val archive = Files.createDirectory(root.resolve("archive"))
        Files.writeString(archive.resolve(PerfArchiveName(LOG).of(UNTIL)), row)
        // As long as the archived log, so the export reads it to see whether it is the same one.
        val rolled = Files.writeString(root.resolve("$LOG.1"), row)
        val disk = FaultyDisk(
            object : DiskFaults() {
                override fun opened(file: Path) {
                    if (file == rolled) FileChannel.open(file, StandardOpenOption.WRITE).use { it.truncate(0) }
                }
            },
        )

        val reply = rows(PerfRowsFileSource(disk.path(root.resolve(LOG)), disk.path(archive)))

        assertEquals(listOf("cursor_segment_shortened"), readErrors(reply))
        assertEquals(1, reply.getValue("rows").jsonArray.size)
    }

    @Test
    fun `an event export says busy while another program holds the cursors`(@TempDir root: Path) {
        record(root, event("one"))
        val lock = root.resolve("perf-cursors.lock")
        FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { other ->
            checkNotNull(other.tryLock())
            val metadata = metadata(events(root))
            assertEquals("busy", JsonScalars.str(metadata, "status"), metadata.toString())
            assertEquals(listOf("cursor_busy"), codes(metadata))
        }
        val after = events(root)
        assertEquals(1, after.getValue("observations").jsonArray.size, after.toString())
    }

    @Test
    fun `an export saved in a layout this version does not know is over instead of misread`(@TempDir root: Path) {
        record(root, event("one"), event("two"))
        val first = events(root, "&page_size=1")
        val next = "&page_size=1&cursor=${JsonScalars.str(first, "next_cursor")}"
        assertEquals(listOf("two"), ids(events(root, next)))
        val saved = root.resolve("evidence-cursors/${JsonScalars.str(metadata(first), "snapshot_id")}.json")
        val manifest = Json.parseToJsonElement(Files.readString(saved)).jsonObject
        Files.writeString(saved, JsonObject(manifest + ("schemaVersion" to JsonPrimitive(2))).toString())

        val reply = events(root, next)

        assertEquals(emptyList<String?>(), ids(reply))
        assertEquals("expired", JsonScalars.str(metadata(reply), "status"))
        assertEquals(listOf("cursor_snapshot_expired"), codes(metadata(reply)))
    }

    @Test
    fun `an event export says to join by daemon run because two runs can reuse an id`(@TempDir root: Path) {
        record(root, event("same", boot = "first"), event("same", boot = "second"))

        val reply = events(root)

        val boots = reply.getValue("observations").jsonArray.map {
            JsonScalars.str(it.jsonObject.getValue("identity").jsonObject, "boot_id")
        }
        assertEquals(listOf("first", "second"), boots)
        assertEquals(listOf("same", "same"), ids(reply))
        val join = JsonScalars.str(metadata(reply), "join").orEmpty()
        assertTrue("boot_id+request_id" in join && "boot_id+observation_id" in join, join)
    }

    private fun rows(source: PerfRowsFileSource): JsonObject =
        PerfQueryRoute(PerfStores(rows = source), UNTIL)
            .ask("/api/perf/turns?contract=1&source=legacy&from=$FROM&until=$UNTIL")

    private fun readErrors(reply: JsonObject): List<String?> =
        codes(reply.getValue("heads").jsonObject.getValue("test").jsonObject)

    private fun events(root: Path, more: String = ""): JsonObject =
        PerfQueryRoute(PerfStores(evidence = PerfEvidenceFileSource(root.resolve("evidence"), clock)), UNTIL)
            .ask("/api/perf/observations?contract=1&head=test&from=$FROM&until=$UNTIL$more")

    private fun metadata(reply: JsonObject): JsonObject = reply.getValue("metadata").jsonObject

    private fun codes(metadata: JsonObject): List<String?> =
        metadata.getValue("read_errors").jsonArray.map { JsonScalars.str(it) }

    private fun ids(reply: JsonObject): List<String?> =
        reply.getValue("record_ids").jsonArray.map { JsonScalars.str(it) }

    private fun record(root: Path, vararg events: PerfObservation) {
        val directory = root.resolve("evidence")
        RequestEvidenceFiles(directory, clock = clock).use { files ->
            val writer = files.forHead("test")
            events.forEach { assertTrue(writer.record(it)) }
            assertTrue(AsyncFileIo.awaitDirectory(directory))
        }
    }

    private fun event(id: String, boot: String = "boot"): PerfObservation = PerfObservation(
        PerfStamp(id, PerfIdentity(boot, "build", "1", "config"), FROM + 1, 1L),
        PerfScope(head = "test"),
        PerfEventKind.REQUEST_ARRIVED,
        links = PerfLinks(requestId = "request"),
    )
}

private const val LOG = "test-perf.jsonl"
private const val FROM = 1_000L
private const val UNTIL = 2_000L
