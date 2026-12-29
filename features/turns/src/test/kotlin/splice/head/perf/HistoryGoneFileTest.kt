// The history row reads each record file once and keeps what it counted for as long as the file does not change. A file
// that is gone has nothing left to keep: its count stayed in memory for the life of the daemon, and a file that came
// back under the same name, size and time was answered from the count of the one that had been deleted.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.HistoryWindow
import splice.core.perf.PerfArchiveName
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.ZoneId

class HistoryGoneFileTest {
    private val utc = ZoneId.of("UTC")
    private val first = utcMinute(2026, 10, 9, 8, 0)
    private val second = utcMinute(2026, 10, 10, 8, 0)

    @Test
    fun `a record file that came back is read again and not answered from the one that was deleted`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        val name = PerfArchiveName(paths.perfStatsFile("h").fileName.toString()).of(first)
        val archived = paths.perfArchiveDir.resolve(name)
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore { null },
            HistoryStores { null },
            WallClock { utcMinute(2026, 10, 15, 12, 0) },
            utc,
            LogSink { },
        )
        application {
            routing { get("/api/history") { routes.read(HistoryWindow(35, utc)).send(call) } }
        }
        val oldest: suspend () -> Long? = {
            val held = Json.parseToJsonElement(client.get("/api/history").bodyAsText()).jsonObject.getValue("held")
            held.jsonObject.getValue("oldest_epoch_ms").jsonPrimitive.longOrNull
        }

        write(archived, first)
        assertEquals(first, oldest())
        Files.delete(archived)
        assertEquals(null, oldest(), "nothing is held once the only file is gone")
        write(archived, second)

        assertEquals(second, oldest(), "the file that came back holds another request")
    }

    /** One request row, in a file whose size and time are the same whatever [ts] it holds. */
    private fun write(file: Path, ts: Long) {
        Files.writeString(file, requestRow(ts) + "\n")
        Files.setLastModifiedTime(file, FileTime.fromMillis(first))
    }
}
