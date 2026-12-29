// The history row says how much disk the kept turns take, so its figure is the size of the files. It was worked out from
// each line after decoding it, as if every line ended in one newline and every byte was valid text: a file whose last
// line has no newline, whose lines end in two characters or that holds a damaged byte read as another size than it has.
package splice.head.perf

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

class HistoryBytesHeldTest {
    private val utc = ZoneId.of("UTC")
    private val row = requestRow(utcMinute(2026, 10, 9, 8, 0))

    /** A row longer than one read of the file, with letters of more than one byte in it. */
    private val long = """{"ts":${utcMinute(2026, 10, 9, 9, 0)},"model":"${"\u00e9m".repeat(100_000)}"}"""

    /** A row whose model holds a byte that is no text in any encoding splice writes. */
    private val damaged = row.toByteArray().also { it[row.indexOf("\"m\"") + 1] = 0xFF.toByte() }

    @Test
    fun `the bytes held are the size of the files, however their lines end and whatever is in them`(
        @TempDir tmp: Path,
    ) = testApplication {
        val paths = StatePaths(baseOverride = tmp.resolve("state")).also { Files.createDirectories(it.stateDir) }
        val live = paths.perfStatsFile("h")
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
        val held: suspend (ByteArray) -> JsonObject = { content ->
            Files.write(live, content)
            Json.parseToJsonElement(client.get("/api/history").bodyAsText()).jsonObject.getValue("held").jsonObject
        }
        val cases = mapOf(
            "whole lines" to "$row\n$long\n$row\n".toByteArray(),
            "a last line with no newline" to "$long\n$row\n$row".toByteArray(),
            "lines that end in two characters" to "$row\r\n$long\r\n$row\r\n".toByteArray(),
            "a damaged byte" to "$row\n$row\n".toByteArray() + damaged + "\n".toByteArray(),
        )

        for ((name, content) in cases) {
            val read = held(content)
            assertEquals(3L, read.getValue("turns").jsonPrimitive.long, name)
            assertEquals(Files.size(live), read.getValue("bytes").jsonPrimitive.long, name)
        }
    }
}
