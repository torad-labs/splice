// A save on Settings > Your data writes the window first and deletes second. A deletion that stops part way is then a
// window that was saved with records left over. It answered "cannot save the window", so the page kept showing the old
// window over records that were already gone, and nothing else history covers was cut.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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

class HistorySavedWindowTest {
    private val utc = ZoneId.of("UTC")
    private val old = utcMinute(2026, 10, 1, 12, 0)

    @Test
    fun `a deletion that stops part way is a saved window with records left over`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        val live = Files.writeString(paths.perfStatsFile("h"), requestRow(old) + "\n")
        val archived = paths.perfArchiveDir.resolve(PerfArchiveName(live.fileName.toString()).of(old))
        Files.writeString(archived, requestRow(old) + "\n")
        val saved = ArrayList<String>()
        val trimmed = ArrayList<Long>()
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore { window ->
                saved += window
                // Between the count and the deletion, the archived file stops being one splice can delete.
                Files.delete(archived)
                Files.createDirectory(archived)
                null
            },
            HistoryStores { moment ->
                trimmed += moment
                "the hourly totals are locked"
            },
            WallClock { utcMinute(2026, 10, 15, 12, 0) },
            utc,
            LogSink { },
        )
        application {
            routing {
                get("/api/history") {
                    routes.read(HistoryWindow(35, utc), call.request.queryParameters["days"]).send(call)
                }
                put("/api/history") { routes.save(call.receiveText()).send(call) }
            }
        }
        val offered = Json.parseToJsonElement(client.get("/api/history?days=7").bodyAsText()).jsonObject
        val moment = offered.getValue("cut").jsonObject.getValue("cutoff_epoch_ms").jsonPrimitive.long

        val answer = client.put("/api/history") { setBody("""{"days":7,"delete_before_epoch_ms":$moment}""") }

        assertEquals(listOf("7"), saved)
        assertFalse(Files.exists(live), "the first file was deleted before the second one stopped the deletion")
        val body = answer.bodyAsText()
        assertEquals(HttpStatusCode.OK, answer.status, "the window was saved, so the save worked: $body")
        val left = Json.parseToJsonElement(body).jsonObject.getValue("not_deleted").jsonPrimitive.content
        assertTrue("the turn records" in left, left)
        assertEquals(listOf(moment), trimmed, "everything else history covers is cut at the same moment")
        assertTrue("the hourly totals are locked" in left, "both leftovers are named: $left")
    }
}
