package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** Saving the capture card says a restart is needed while the running store keeps bodies at another length than the
 *  file now asks for, and only then: the length it already keeps, sent back, needs none. */
internal class CaptureRestartTest : GatewayTraceSupport() {
    /** What the running daemon answers to capture left on with [size] written beside it. */
    private suspend fun restartFor(size: String): String = HttpClient(CIO).use { console ->
        val response = console.put("$api/box/capture") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/json")
            setBody("""{"enabled":true$size}""")
        }
        assertEquals(200, response.status.value, response.bodyAsText())
        Json.parseToJsonElement(response.bodyAsText()).jsonObject.text("restart_required")
    }

    @Test
    fun `a size the running store already keeps needs no restart, and a new one needs it until it is undone`() =
        runBlocking {
            withProvider { upstream ->
                Files.writeString(config, topology(upstream))
                running {
                    val answers = listOf(
                        ""","max_body_chars":4096,"retention_days":2""",
                        ""","max_body_chars":64""",
                        ""","max_body_chars":64""",
                        ""","max_body_chars":4096""",
                    ).map { it to restartFor(it) }

                    assertEquals(listOf("false", "true", "true", "false"), answers.map { it.second }, "$answers")
                }
            }
        }
}
