// door-network (docs/specs/door-network.md): another machine's splice discovers the models this machine's door
// serves as it discovers any provider's. A provider there in the anthropic-passthrough dialect whose base_url is this
// machine's share door (`http://<machine>:3097/door`) asks `{base}/v1/models` with the fixed word every node sends as
// its bearer; the share listener answers with the list a team's door gives (DoorCatalog), and model discovery reads
// each model in it by the id, name and window the door lists. Another machine's `claude` launches on this door to
// discover the same list, starting on a model in it.
package splice.app.desktop

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.config.StatePaths
import splice.core.testing.TestPorts
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.SHARE_NODE_TOKEN
import splice.core.util.EnvReader
import splice.head.awaitListening
import splice.models.discovery.Discovery
import splice.models.discovery.ModelDiscovery
import splice.models.list.ModelCredentialSource
import splice.topology.TopologyLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NetworkDoorModelsDaemonTest {
    private val control = TestPorts.reserve()
    private val share = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private lateinit var daemon: Daemon

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val key = Files.writeString(tmp.resolve("alpha.json"), """{"api_key":"alpha-secret-key"}""")
        val toml = """
            [daemon]
            control_port = $control

            [share]
            enabled = true
            port = $share

            [providers.alpha]
            dialect = "anthropic-passthrough"
            base_url = "${alpha.baseUrl}"
            auth = { kind = "api-key", file = "$key" }

            [[providers.alpha.models]]
            id = "alpha-1"
            context_window = 200000
        """.trimIndent() + "\n"
        daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = StatePaths(baseOverride = tmp.resolve("state")),
            log = {},
            topologyPath = Files.writeString(tmp.resolve("splice.toml"), toml),
        )
        runBlocking { daemon.start() }
        awaitListening(control, share)
    }

    @AfterAll
    fun tearDown() {
        runBlocking { daemon.stop() }
        alpha.stop()
    }

    @Test
    fun `a provider whose base_url is this machine's door discovers every model the door lists`() {
        val asked = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$share/door/v1/models")).GET().build()
        val answer = http.send(asked, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        val listed = json.parseToJsonElement(answer.body()).jsonObject.getValue("data").jsonArray.map { it.jsonObject }
        assertEquals(listOf("claude-alpha--alpha-1"), listed.map { it.getValue("id").jsonPrimitive.content })

        val door = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "http://127.0.0.1:$share/door",
            auth = AuthConfig("api-key", env = "DOOR_KEY"),
        )
        val discovered = ModelDiscovery(ModelCredentialSource { _, _, _ -> SHARE_NODE_TOKEN })
            .discover("torad", door, EnvReader { null })
        val found = discovered as? Discovery.Found ?: error("the door's list was not discovered: $discovered")
        assertEquals("http://127.0.0.1:$share/door/v1/models", found.url)
        val row = listed.single()
        val model = found.models.single()
        assertEquals(row.getValue("id").jsonPrimitive.content, model.id)
        assertEquals(row.getValue("display_name").jsonPrimitive.content, model.label)
        assertEquals(200_000L, row.getValue("max_input_tokens").jsonPrimitive.long)
        assertEquals(200_000L, model.contextWindow)
    }

    @Test
    fun `another machine's claude discovers the door's list and starts on a model in it`() {
        val launch = json.parseToJsonElement(read("/door/launch")).jsonObject
        assertTrue(launch.getValue("listsModels").jsonPrimitive.boolean, "the launch there leaves /model to discovery")
        val listed = json.parseToJsonElement(read("/door/v1/models")).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val starting = launch.getValue("model").jsonPrimitive.content
        assertTrue(starting in listed, "$starting is not in the door's list $listed")
    }

    private fun read(path: String): String {
        val asked = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$share$path")).GET().build()
        val answer = http.send(asked, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, answer.statusCode(), answer.body())
        return answer.body()
    }
}
