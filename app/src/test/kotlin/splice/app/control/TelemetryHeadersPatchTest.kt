// The headers a telemetry collector is sent, saved through PATCH /api/config. A header written twice used to be saved
// with only its last value, so the collector got a header the person had not chosen and nothing said so.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

class TelemetryHeadersPatchTest {
    @Test
    fun `telemetry headers that name one header twice are refused, and one of each is saved`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val statePaths = StatePaths(baseOverride = dir.resolve("state"))
        val mgmt = MgmtKey(statePaths)
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(statePaths),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        control.start()
        try {
            HttpClient(CIO).use { client ->
                suspend fun save(headers: String): JsonObject {
                    val body = client.patch("http://127.0.0.1:${control.listeningPort}/api/config") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                        header("Content-Type", "application/json")
                        setBody(JsonObject(mapOf("telemetryOtlpHeaders" to JsonPrimitive(headers))).toString())
                    }.bodyAsText()
                    return Json.parseToJsonElement(body).jsonObject
                }

                val twice = save("""{"x-team":"a","x-team":"b"}""")
                assertEquals(setOf("telemetryOtlpHeaders"), twice.getValue("rejected").jsonObject.keys, "$twice")
                assertEquals(emptySet<String>(), twice.getValue("applied").jsonObject.keys, "$twice")

                val once = save("""{"x-team":"a","x-other":"b"}""")
                assertEquals(setOf("telemetryOtlpHeaders"), once.getValue("applied").jsonObject.keys, "$once")
            }
        } finally {
            control.stop()
        }
    }
}
