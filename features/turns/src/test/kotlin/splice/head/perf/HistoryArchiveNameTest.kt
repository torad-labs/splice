// The history on Settings > Your data counts a head's request records, and a shorter window deletes what it counted.
// An archived generation is known by the date in its name, so a file whose name holds no real date is somebody else's:
// read leniently, Feb 30 became Feb 28 and the stray file was counted and then deleted as history.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.HistoryWindow
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset

class HistoryArchiveNameTest {
    @Test
    fun `a file whose archive date is on no calendar is not counted as history`(@TempDir tmp: Path) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
        listOf("h-perf.jsonl-20260228T000000Z", "h-perf.jsonl-20260230T000000Z").forEach { name ->
            Files.writeString(paths.perfArchiveDir.resolve(name), """{"ts":1772200000000,"outcome":"ok"}""" + "\n")
        }
        val routes = HistoryRoutes(paths, HistoryWindowStore { null }, zone = ZoneOffset.UTC)
        application {
            routing { get("/api/history") { routes.read(HistoryWindow(35, ZoneOffset.UTC)).send(call) } }
        }

        val body = client.get("/api/history").bodyAsText()

        val held = Json.parseToJsonElement(body).jsonObject.getValue("held").jsonObject
        assertEquals(1, held.getValue("turns").jsonPrimitive.int, "only the generation of Feb 28 is history: $body")
    }
}
