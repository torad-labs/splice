// A save on Settings > Your data deletes from the folders its count was read from, and from no other. The count is
// taken when the save arrives and the deletion runs later, on the file lane, so a folder can change in between. One
// that became a link sent the deletion to whatever the link names, and one that could not be looked up read as
// holding nothing, so the save answered that the turns were deleted while every one of them was still there. The window
// itself is saved by then, so the answer is a save that names the records it left.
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
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.time.ZonedDateTime

class HistoryPruneDirectoryTest {
    private val utc = ZoneId.of("UTC")
    private val now = moment(15)
    private val oldRow = """{"ts":${moment(1)},"model":"m","outcome":"ok"}""" + "\n"

    @TempDir
    lateinit var tmp: Path

    /** The folder the state root is in. */
    private val home by lazy { Files.createDirectory(tmp.resolve("home")) }
    private val paths by lazy {
        StatePaths(baseOverride = home.resolve("state")).also { Files.createDirectories(it.perfArchiveDir) }
    }
    private val live by lazy { paths.perfStatsFile("h") }
    private val archived by lazy {
        paths.perfArchiveDir.resolve(PerfArchiveName(live.fileName.toString()).of(moment(2)))
    }

    @Test
    fun `an archive folder that became a link after the count loses nothing, and neither does what it names`() {
        val elsewhere = Files.createDirectory(tmp.resolve("elsewhere"))
        val movedArchive = tmp.resolve("moved-archive")
        val linked = Files.writeString(elsewhere.resolve(archived.fileName), oldRow)

        val answer = saveAfter {
            Files.move(paths.perfArchiveDir, movedArchive)
            Files.createSymbolicLink(paths.perfArchiveDir, elsewhere)
        }

        assertTrue(Files.exists(linked), "the file behind the link was never counted, so it is never deleted")
        assertEquals(oldRow, Files.readString(movedArchive.resolve(archived.fileName)))
        assertEquals(oldRow, Files.readString(live), "nothing is deleted when one of the folders is not the one read")
        assertSavedWithRecordsLeft(answer)
    }

    @Test
    fun `a state folder that cannot be looked up is said to hold its turns still and not to be empty`() {
        val movedHome = tmp.resolve("moved-home")
        val held = movedHome.resolve(home.relativize(live))

        val answer = saveAfter {
            // With a file where its parent was, the folder is not proven absent: it cannot be looked up at all.
            Files.move(home, movedHome)
            Files.writeString(home, "")
        }

        assertEquals(oldRow, Files.readString(held), "the turn is still held")
        assertSavedWithRecordsLeft(answer)
    }

    /** The window was saved before the deletion began, so the answer is a save that names what is still there. */
    private fun assertSavedWithRecordsLeft(answer: Pair<HttpStatusCode, String>) {
        assertEquals(HttpStatusCode.OK, answer.first, answer.second)
        val left = Json.parseToJsonElement(answer.second).jsonObject["not_deleted"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("the turn records" in left, "the answer must name the records it left: ${answer.second}")
    }

    /** One old turn in each folder, read and then deleted through the history routes. [change] happens once the save
     *  counted what it deletes, and before it deletes. The answer is the save's status and body. */
    private fun saveAfter(change: () -> Unit): Pair<HttpStatusCode, String> {
        Files.writeString(live, oldRow)
        Files.writeString(archived, oldRow)
        val routes = HistoryRoutes(
            paths,
            HistoryWindowStore {
                change()
                null
            },
            HistoryStores { null },
            WallClock { now },
            utc,
            LogSink { },
        )
        lateinit var answer: Pair<HttpStatusCode, String>
        testApplication {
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
            assertEquals(2, cut.getValue("turns").jsonPrimitive.int, "both turns are on offer: $offered")
            val moment = cut.getValue("cutoff_epoch_ms").jsonPrimitive.long
            val saved = client.put("/api/history") { setBody("""{"days":7,"delete_before_epoch_ms":$moment}""") }
            answer = saved.status to saved.bodyAsText()
        }
        return answer
    }

    /** Noon on a day of October 2026, in UTC. */
    private fun moment(day: Int): Long =
        ZonedDateTime.of(2026, 10, day, 12, 0, 0, 0, utc).toInstant().toEpochMilli()
}
