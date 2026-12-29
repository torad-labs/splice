// A save on Settings > Your data names the moment to delete before. One that names it wrongly cannot be done as it was
// asked: it was read as a save that deletes nothing, so the window changed, the answer was a plain success and every
// record was still there.
package splice.head.perf

import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId

class HistoryMomentRefusedTest {
    @Test
    fun `a save whose moment is no moment is refused, and one that names none only saves the window`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.stateDir) }
        val live = Files.writeString(paths.perfStatsFile("h"), requestRow(utcMinute(2026, 10, 1, 12, 0)) + "\n")
        val saved = ArrayList<String>()
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore { window ->
                saved += window
                null
            },
            HistoryStores { null },
            WallClock { utcMinute(2026, 10, 15, 12, 0) },
            ZoneId.of("UTC"),
            LogSink { },
        )
        application {
            routing { put("/api/history") { routes.save(call.receiveText()).send(call) } }
        }

        for (moment in listOf("\"oops\"", "1.5", "{}", "[1]", "true")) {
            val answer = client.put("/api/history") { setBody("""{"days":7,"delete_before_epoch_ms":$moment}""") }
            val body = answer.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, answer.status, "$moment: $body")
            assertTrue("delete_before_epoch_ms" in body, "the refusal names what was wrong: $body")
        }
        assertEquals(emptyList<String>(), saved, "a refused save changes no window")

        for (request in listOf("""{"days":7}""", """{"days":7,"delete_before_epoch_ms":null}""")) {
            val answer = client.put("/api/history") { setBody(request) }
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        }
        assertEquals(listOf("7", "7"), saved)
        assertEquals(1, Files.readAllLines(live).size, "a save that names no moment deletes nothing")
    }
}
