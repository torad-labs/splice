// A save that deletes old turns says in the log how many went, and that is the number the person was shown. A step
// splice answered itself is on the disk and goes with the rest, but it is no turn: the offer left it out and the log
// line counted it.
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
import java.util.concurrent.CopyOnWriteArrayList

class HistoryPruneLogTest {
    private val utc = ZoneId.of("UTC")
    private val old = utcMinute(2026, 10, 1, 12, 0)
    private val step = """{"ts":$old,"model":"m","outcome":"ok","local_step":1}"""

    @Test
    fun `the log names the turns a cut took and not the steps splice answered itself`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        val live = paths.perfStatsFile("h")
        val kept = requestRow(utcMinute(2026, 10, 14, 12, 0))
        Files.writeString(live, listOf(requestRow(old), step, kept).joinToString("\n") + "\n")
        val steps = paths.perfArchiveDir.resolve(PerfArchiveName(live.fileName.toString()).of(old))
        Files.writeString(steps, step + "\n")
        val said = CopyOnWriteArrayList<String>()
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore { null },
            HistoryStores { null },
            WallClock { utcMinute(2026, 10, 15, 12, 0) },
            utc,
            LogSink { said += it },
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
        val cut = offered.getValue("cut").jsonObject
        assertEquals(1L, cut.getValue("turns").jsonPrimitive.long, "one turn is on offer")
        val moment = cut.getValue("cutoff_epoch_ms").jsonPrimitive.long
        val saved = client.put("/api/history") { setBody("""{"days":7,"delete_before_epoch_ms":$moment}""") }

        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertEquals(listOf(kept), Files.readAllLines(live), "the old step went with the old turn")
        assertFalse(Files.exists(steps), "a file of nothing but old steps is deleted")
        val bytes = cut.getValue("bytes").jsonPrimitive.long
        assertEquals(
            listOf("[history] pruned 1 turn(s), $bytes byte(s): 1 file(s) deleted, 1 rewritten\n"),
            said.filter { "pruned" in it },
        )
    }
}
