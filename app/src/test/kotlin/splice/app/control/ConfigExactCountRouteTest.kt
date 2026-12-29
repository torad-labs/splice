// A whole number set over PATCH /api/config is the number splice keeps: read back from the same route, not the nearest
// one a double can hold.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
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

private const val COUNT = "usageWarnTokens5h"

class ConfigExactCountRouteTest {
    @Test
    fun `a whole number above what a double holds is kept as written, and a fraction still reads`(
        @TempDir root: Path,
    ) = runBlocking<Unit> {
        val state = StatePaths(baseOverride = root.resolve("state"))
        val mgmt = MgmtKey(state)
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(state),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        control.start()
        try {
            HttpClient(CIO).use { client ->
                val kept = listOf("9007199254740993", "1500.0", "\"9007199254740995\"").map { written ->
                    val body = client.patch("http://127.0.0.1:${control.listeningPort}/api/config") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                        header("Content-Type", "application/json")
                        setBody("""{"$COUNT":$written}""")
                    }.bodyAsText()
                    val applied = Json.parseToJsonElement(body).jsonObject.getValue("applied").jsonObject
                    applied[COUNT]?.jsonPrimitive?.content
                }
                assertEquals(listOf("9007199254740993", "1500", "9007199254740995"), kept)
            }
        } finally {
            control.stop()
        }
    }
}
