// NEW: a head's saved stop that does not say when saving stopped is told to the log, and one that was never saved is
// not, while the kept route answers the same null for both.
package splice.head.wire

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.trace.TraceDirPort
import splice.head.trace.body.TraceStopFile
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

class TraceStopReadTest {
    private val noCompaction = object : HeadCompactSource {
        override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
    }

    /** The log lines of a head that starts with [saved] as its stop, once the kept route has answered for it. */
    private fun startedWith(root: Path, saved: Path): List<String> {
        val said = mutableListOf<String>()
        val switch = TraceSwitch(true, WallClock { 1_000L }, TraceStopFile(saved, LogSink { said += it }))
        val routes = TraceDeleteRoutes(
            TurnsHeadLookup { listOf(TurnsHead(it, noCompaction, trace = switch)) },
            TraceDirPort { root },
            ConfigService(StatePaths(baseOverride = root.resolve("state")), envReader = EnvReader { null }),
        )
        testApplication {
            routing { get("/kept") { routes.kept("alpha").send(call) } }
            val kept = Json.parseToJsonElement(client.get("/kept").bodyAsText()).jsonObject
            assertEquals(JsonNull, kept["saving_stopped_at_epoch_ms"], "no time that was read: $kept")
        }
        return said
    }

    @Test
    fun `a saved stop with no time or no reason is said to have not read`(@TempDir root: Path) {
        listOf("{}", """{"at_epoch_ms":5}""", """{"reason":"full"}""").forEach { text ->
            val said = startedWith(root, Files.writeString(root.resolve("alpha.saving-stopped"), text))
            assertEquals(1, said.count { "did not read" in it }, "$text: $said")
        }
    }

    @Test
    fun `a saved stop that cannot be reached is said to have not read`(@TempDir root: Path) {
        val file = Files.writeString(root.resolve("not-a-directory"), "x")

        val said = startedWith(root, file.resolve("alpha.saving-stopped"))

        assertEquals(1, said.count { "did not read" in it }, "$said")
    }

    @Test
    fun `a head that never stopped saving says nothing`(@TempDir root: Path) {
        assertEquals(emptyList<String>(), startedWith(root, root.resolve("alpha.saving-stopped")))
    }
}
