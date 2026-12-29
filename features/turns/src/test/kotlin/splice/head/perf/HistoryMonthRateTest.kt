// The history row reads "About N MB a month" from what the last seven days wrote. A week of more than about 3.5 GB
// made the sum behind it too large for a whole number, and the row showed a month of less than nothing.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import java.time.ZoneId

private const val ROW_FILL_BYTES = 1024 * 1024
private const val ROWS_PER_FILE = 32

// One file of 32 MiB under this many names is 3.6 GB to a reader, and 32 MiB on the disk.
private const val FILE_NAMES = 108

class HistoryMonthRateTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun `a week of several gigabytes is a month of thirty sevenths of it`(@TempDir tmp: Path) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        val yesterday = utcMinute(2026, 10, 14, 12, 0)
        val row = """{"ts":$yesterday,"model":"${"m".repeat(ROW_FILL_BYTES)}","outcome":"ok"}""" + "\n"
        val names = PerfArchiveName(paths.perfStatsFile("h").fileName.toString())
        val first = Files.writeString(paths.perfArchiveDir.resolve(names.of(yesterday)), row.repeat(ROWS_PER_FILE))
        for (second in 1 until FILE_NAMES) {
            Files.createLink(paths.perfArchiveDir.resolve(names.of(yesterday + second * 1_000L)), first)
        }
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

        val body = Json.parseToJsonElement(client.get("/api/history").bodyAsText()).jsonObject

        val written = Files.size(first) * FILE_NAMES
        assertEquals(written, body.getValue("held").jsonObject.getValue("bytes").jsonPrimitive.long)
        assertEquals(written * 30 / 7, body.getValue("rate_bytes_per_month").jsonPrimitive.long)
    }
}
