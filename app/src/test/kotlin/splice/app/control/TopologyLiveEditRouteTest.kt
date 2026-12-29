// GET and PUT /api/topology over HTTP on a real control server, reading and writing a real splice.toml: which quirks
// the page may offer, and which edits the running daemon applies with no restart.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyWriter
import java.nio.file.Files
import java.nio.file.Path

private const val ROUTE = "/api/topology"

class TopologyLiveEditRouteTest {
    @TempDir
    lateinit var tmp: Path

    private val file by lazy { Files.writeString(tmp.resolve("splice.toml"), "[daemon]\nrefresh_prices = true\n") }

    /** Runs [test] with a way to ask the route: a GET with no body, a PUT with one. */
    private fun serve(test: suspend (suspend (String?) -> JsonObject) -> Unit) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val key = MgmtKey(paths)
        val control = controlServerWith(
            health = healthFor(emptyMap()),
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = key, log = {}),
        )
        control.fixture.topology =
            TopologyWriter(file, tmp.resolve("backups"), TopologyParse { TopologyLoader.parse(it) })
        val client = HttpClient(CIO) { expectSuccess = false }
        try {
            runBlocking {
                control.start()
                test { body ->
                    val answer = client.request("http://127.0.0.1:${control.listeningPort}$ROUTE") {
                        method = if (body == null) HttpMethod.Get else HttpMethod.Put
                        header("Authorization", "Bearer ${key.get()}")
                        body?.let { setBody(it) }
                    }
                    assertEquals(200, answer.status.value, answer.bodyAsText())
                    Json.parseToJsonElement(answer.bodyAsText()).jsonObject
                }
            }
        } finally {
            client.close()
            control.stop()
        }
    }

    @Test
    fun `turning price refresh off needs no restart, and moving the control port does`() = serve { ask ->
        suspend fun edited(from: String, to: String): JsonObject {
            val stored = ask(null).getValue("topology").toString()
            assertTrue(from in stored, stored)
            return ask("{\"topology\":${stored.replace(from, to)}}")
        }

        val refresh = edited("\"refresh_prices\":true", "\"refresh_prices\":false")
        assertTrue(refresh.getValue("ok").jsonPrimitive.boolean, refresh.toString())
        assertTrue("refresh_prices = false" in Files.readString(file), Files.readString(file))
        assertEquals(false, refresh.getValue("restart_required").jsonPrimitive.boolean, refresh.toString())

        val port = edited("\"refresh_prices\":false", "\"refresh_prices\":false,\"control_port\":3196")
        assertTrue(port.getValue("ok").jsonPrimitive.boolean, port.toString())
        assertEquals(true, port.getValue("restart_required").jsonPrimitive.boolean, port.toString())
    }

    @Test
    fun `the quirks offered for a Responses provider hold the prefill switch and not the retired timeout`() =
        serve { ask ->
            val quirks = ask(null).getValue("vocab").jsonObject.getValue("quirks").jsonArray.map { it.jsonObject }
            fun dialects(name: String) = quirks.singleOrNull { it.getValue("name").jsonPrimitive.content == name }
                ?.getValue("dialects")?.jsonArray?.map { it.jsonPrimitive.content }
            assertEquals(listOf("openai-responses"), dialects("websocket_prefill"))
            assertEquals(null, dialects("code_mode_timeout_ms"))
        }
}
