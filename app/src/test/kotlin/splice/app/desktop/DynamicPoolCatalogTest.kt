package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

class DynamicPoolCatalogTest {
    @Test
    fun `an empty headless pool boots and the next checked roster owns discovery and launch`(@TempDir root: Path) =
        runBlocking {
            PoolCatalogRig(root).use { rig ->
                rig.boot()
                rig.expect(emptyList(), null)

                rig.publish(rig.first)
                rig.expect(listOf("current-z", "current-a"), "current-z")
                rig.publishMembers("gpu" to rig.first, "spare" to rig.second)
                rig.expect(listOf("current-z", "current-a", "replacement"), "current-z")
                rig.publishMembers("spare" to rig.second, "gpu" to rig.first)
                rig.expect(listOf("replacement", "current-z", "current-a"), "replacement")
                rig.publish(rig.second)
                rig.expect(listOf("replacement"), "replacement")

                rig.second.stop()
                rig.expect(emptyList(), null)
                rig.publish(rig.first)
                rig.expect(listOf("current-z", "current-a"), "current-z")
            }
        }

    @Test
    fun `an explicit first pin never takes a stale declared row when the directory is empty`(@TempDir root: Path) =
        runBlocking {
            PoolCatalogRig(root).use { rig ->
                rig.boot(
                    """
                    pinned_model = "@first"
                    model_slots = { opus = "@first" }
                    models = [{ id = "not-on-the-box", context_window = 64000 }]
                    """.trimIndent(),
                )
                rig.expect(emptyList(), null)
                rig.publish(rig.second)
                rig.expect(listOf("replacement"), "replacement")
                rig.publish(null)
                rig.expect(emptyList(), null)
            }
        }
}

private class PoolCatalogRig(private val root: Path) : AutoCloseable {
    val first = FormatProvider(Format.CHAT, "current-z", "first").apply {
        roster = listOf("current-z", "current-a")
    }
    val second = FormatProvider(Format.CHAT, "replacement", "second")
    private val control = TestPorts.reserve()
    private val team = TestPorts.reserve()
    private val client = HttpClient(CIO)
    private val paths = StatePaths(baseOverride = root.resolve("state"))
    private val config = root.resolve("splice.toml")
    private val directory = root.resolve("upstreams.json")
    private lateinit var daemon: Daemon
    private val terminal by lazy { FileHeldKey(paths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private val management by lazy { MgmtKey(paths).get() }
    private val controlUrl get() = "http://127.0.0.1:$control"

    suspend fun boot(selectors: String = "") {
        publish(null)
        val key = Files.writeString(root.resolve("box.key"), "fixture-provider-key")
        val toml = """
            [daemon]
            control_port = $control
            [server]
            listen = "127.0.0.1:$team"
            commands = ["box"]
            [server.upstreams.box]
            file = "upstreams.json"
            every_seconds = 1
            [providers.box]
            dialect = "openai-chat"
            auth = { kind = "api-key", file = "$key" }
            health_seconds = 1
        """.trimIndent() + "\n" + selectors
        Files.writeString(config, toml)
        val topology = TopologyLoader.loadForBoot(config).topology
        daemon = Daemon(topology, statePaths = paths, log = {}, topologyPath = config)
        daemon.start()
        awaitListening(control, team)
    }

    fun publish(provider: FormatProvider?) {
        if (provider == null) publishMembers() else publishMembers("gpu" to provider)
    }

    fun publishMembers(vararg members: Pair<String, FormatProvider>) {
        val rows = members.joinToString(",", prefix = "[", postfix = "]") { (name, provider) ->
            """{"name":"$name","url":"${provider.baseUrl}"}"""
        }
        Files.writeString(directory, rows)
    }

    suspend fun expect(ids: List<String>, model: String?) {
        val expected = ids.map { "claude-box--$it" }
        withTimeout(15_000) {
            while (published() != ids || roster() != expected) delay(100.milliseconds)
        }
        val launched = launchModel()
        assertEquals(model?.let { "claude-box--$it" }, launched)
        assertFalse("@first" in launched.orEmpty())
    }

    private suspend fun published(): List<String> {
        val response = client.get("$controlUrl/api/models") { header("Authorization", "Bearer $management") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val models = Json.parseToJsonElement(body).jsonObject["models"]?.jsonArray.orEmpty()
        return models.filter { it.jsonObject.getValue("provider").jsonPrimitive.content == "box" }
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    private suspend fun roster(): List<String> {
        val response = client.get("$controlUrl/door/v1/models") { header("Authorization", "Bearer $terminal") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonArray
        return data.map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    private suspend fun launchModel(): String? {
        val response = client.post("$controlUrl/launch/claude") {
            header("Authorization", "Bearer $management")
            header("Content-Type", "application/x-www-form-urlencoded")
            setBody("dangerouslySkipPermissions=no")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val env = Json.parseToJsonElement(body).jsonObject.getValue("env").jsonObject
        return env["ANTHROPIC_MODEL"]?.jsonPrimitive?.content?.takeIf(String::isNotEmpty)
    }

    override fun close() {
        runBlocking { if (::daemon.isInitialized) daemon.stop() }
        first.stop()
        second.stop()
        client.close()
    }
}
