// An install that kept its request records longer than a number of days can count still keeps its history after an upgrade:
// its old window carries over as the longest one, never as the 35-day default. Read over HTTP from Settings' history row.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

class KeptWindowCarryOverTest {

    @Test
    fun `an old records window past the longest count of days is not shortened to the default`(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val config = ConfigService(paths, headOverrides = mapOf("perfArchiveRetentionDays" to "2147483648"))
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = config,
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        control.fixture.turnStatistics = paths
        val window = HttpClient(CIO).use { client ->
            try {
                runBlocking {
                    control.start()
                    val reply = client.get("http://127.0.0.1:${control.listeningPort}/api/history") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                    }
                    Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("window").jsonObject
                }
            } finally {
                control.stop()
            }
        }

        assertEquals("2147483647", window.getValue("days").jsonPrimitive.content, "$window")
    }
}
