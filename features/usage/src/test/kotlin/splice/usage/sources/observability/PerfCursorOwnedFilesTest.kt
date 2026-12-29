package splice.usage.sources.observability

import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.usage.sources.PerfRowsFileSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class PerfCursorOwnedFilesTest {
    private val id = "0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f"

    @Test
    fun `a rows query deletes expired cursor files and leaves files Splice did not write`(@TempDir root: Path) {
        val log = root.resolve("test-perf.jsonl")
        Files.writeString(log, "{\"ts\":1500,\"model\":\"test\",\"outcome\":\"ok\"}\n")
        val personal = Files.createDirectory(root.resolve("personal-cursors"))
        val rows = Files.createDirectory(root.resolve("old-perf.jsonl-cursors"))
        val evidence = Files.createDirectory(root.resolve("perf-evidence-cursors"))
        val unrelated = listOf("notes.txt", "$id.json").map { stale(personal.resolve(it)) } +
            listOf("notes.txt", "$id.idx.bak").map { stale(rows.resolve(it)) }
        val folder = Files.createDirectory(rows.resolve("${id.replace('0', '1')}.idx"))
        Files.setLastModifiedTime(folder, LONG_AGO)
        // The last is what a save that never finished leaves behind.
        val expired = listOf("$id.idx", "$id.json", "$id.seen", ".secure123.tmp").map { stale(rows.resolve(it)) } +
            listOf(stale(evidence.resolve("$id.seen")))
        val live = Files.writeString(rows.resolve("${id.replace('0', '2')}.idx"), "live")

        val route = PerfQueryRoute(PerfStores(rows = PerfRowsFileSource(log)), nowMs = 12_000)
        val reply = route.ask("/api/perf/turns?contract=1&source=legacy&from=1000&until=12000")

        assertEquals("ok", JsonScalars.str(reply, "status"), reply.toString())
        assertEquals(1, reply.getValue("rows").jsonArray.size)
        val kept = unrelated + listOf(folder, live)
        assertEquals(kept, kept.filter { Files.exists(it) }, "files no cursor owns, and a cursor still in use")
        assertEquals(emptyList<Path>(), expired.filter { Files.exists(it) }, "expired cursor files")
    }

    private fun stale(file: Path): Path = Files.setLastModifiedTime(Files.writeString(file, "old"), LONG_AGO)
}

private val LONG_AGO = FileTime.fromMillis(0)
