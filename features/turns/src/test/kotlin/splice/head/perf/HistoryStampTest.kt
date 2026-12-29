// A row is old only when its OWN timestamp says so. The history row counts what a shorter window would delete and then
// deletes it, and both read a row's stamp the cheap way, without parsing the row. Read too cheaply, a number that is
// not the row's stamp dates it: a `ts` inside a nested object, or the digits a damaged stamp happens to begin with.
// Such a row reads as written in 1970, so every cut counts it and takes it, however recent it is.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.HistoryWindow
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime

class HistoryStampTest {
    private val utc = ZoneId.of("UTC")
    private val now = moment(10, 15, 12)
    private val old = moment(1, 12, 0)
    private val recent = moment(9, 8, 0)

    @Test
    fun `a cut neither counts nor deletes a row whose own timestamp does not say it is old`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        val reallyOld = """{"ts":$old,"model":"m","outcome":"ok"}"""
        val kept = listOf(
            // Written yesterday. The 17 belongs to the object inside it.
            """{"meta":{"ts":17},"ts":$recent,"model":"m","outcome":"ok"}""",
            // No number at all: a stamp that only begins with digits.
            """{"ts":17x,"model":"m","outcome":"ok"}""",
            // Torn inside the stamp, so what is there is the start of a number and not the number.
            """{"ts":17""",
        )
        Files.writeString(paths.perfStatsFile("h"), (listOf(reallyOld) + kept).joinToString("\n") + "\n")
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore { null },
            HistoryStores { null },
            WallClock { now },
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

        val offered = read(client.get("/api/history?days=7"))
        val held = offered.getValue("held").jsonObject
        val cut = offered.getValue("cut").jsonObject
        assertEquals(4, held.getValue("turns").jsonPrimitive.int, "all four are on the disk")
        assertEquals(1, cut.getValue("turns").jsonPrimitive.int, "only the row written on Oct 1 is on offer")
        assertEquals(
            old,
            held.getValue("oldest_epoch_ms").jsonPrimitive.long,
            "the history begins at the oldest row that has a date, not in 1970",
        )

        val saved = client.put("/api/history") {
            setBody("""{"days":7,"delete_before_epoch_ms":${cut.getValue("cutoff_epoch_ms").jsonPrimitive.long}}""")
        }

        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertEquals(kept, Files.readAllLines(paths.perfStatsFile("h")), "the cut took the one row it counted")
        val left = read(client.get("/api/history")).getValue("held").jsonObject
        assertEquals(3, left.getValue("turns").jsonPrimitive.int)
        assertEquals(
            recent,
            left.getValue("oldest_epoch_ms").jsonPrimitive.long,
            "yesterday's row is dated by its own stamp, so it is where the history now begins",
        )
    }

    private suspend fun read(response: HttpResponse): JsonObject {
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        return Json.parseToJsonElement(body).jsonObject
    }

    /** A minute of October 2026, in UTC. */
    private fun moment(day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(2026, 10, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()
}
