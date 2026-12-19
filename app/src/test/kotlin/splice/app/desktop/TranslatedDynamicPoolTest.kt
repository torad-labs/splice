package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

internal class TranslatedDynamicPoolTest {
    @Test
    fun `translated door turns follow their listed model across disjoint members and a same name swap`(
        @TempDir root: Path,
    ) = runTest {
        withContext(Dispatchers.Default) {
            val a = FormatProvider(Format.CHAT, "model-a", "answer from first")
            val b = FormatProvider(Format.CHAT, "model-b", "answer from second")
            val replacement = FormatProvider(Format.CHAT, "model-c", "answer from replacement")
            val rig = TranslatedDoorPool(root)
            try {
                rig.publish(a, b)
                rig.start()
                rig.awaitModels("model-a", "model-b")
                rig.expectAnswer("model-a", "answer from first")
                rig.expectAnswer("model-b", "answer from second")

                rig.publish(a, replacement)
                rig.awaitModels("model-a", "model-c")
                rig.expectAnswer("model-c", "answer from replacement")
                val (status, gone) = rig.ask("model-b")
                assertEquals(400, status, gone)
                assertTrue("\"error\"" in gone, gone)
                assertFalse("answer from " in gone, gone)
            } finally {
                rig.stop()
                a.stop()
                b.stop()
                replacement.stop()
            }
        }
    }
}

private class TranslatedDoorPool(private val root: Path) {
    private val client = HttpClient(CIO)
    private val control = TestPorts.reserve()
    private val team = TestPorts.reserve()
    private val base = "http://127.0.0.1:$control/door/v1"
    private val paths = StatePaths(baseOverride = root.resolve("state"))
    private val terminal by lazy { FileHeldKey(paths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private var daemon: Daemon? = null

    suspend fun start() {
        val key = Files.writeString(root.resolve("box.key"), "fixture-provider-key")
        val config = Files.writeString(
            root.resolve("splice.toml"),
            """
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
            """.trimIndent(),
        )
        val topology = TopologyLoader.loadForBoot(config).topology
        val opened = Daemon(topology, statePaths = paths, log = {}, topologyPath = config)
        daemon = opened
        opened.start()
        awaitListening(control, team)
    }

    fun publish(first: FormatProvider, second: FormatProvider) {
        val rows = """[{"name":"first","url":"${first.baseUrl}"},{"name":"second","url":"${second.baseUrl}"}]"""
        Files.writeString(root.resolve("upstreams.json"), rows)
    }

    suspend fun awaitModels(vararg ids: String) {
        val expected = ids.map { "claude-box--$it" }
        var listed = models()
        withTimeoutOrNull(15_000) {
            while (listed != expected) {
                delay(50.milliseconds)
                listed = models()
            }
        }
        assertEquals(expected, listed)
    }

    private suspend fun models(): List<String> {
        val response = client.get("$base/models") { header("Authorization", "Bearer $terminal") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return Json.parseToJsonElement(body).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    suspend fun ask(id: String): Pair<Int, String> {
        val response = client.post("$base/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("X-Claude-Code-Session-Id", "same-session")
            setBody("""{"model":"claude-box--$id","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}""")
        }
        return response.status.value to response.bodyAsText()
    }

    suspend fun expectAnswer(id: String, answer: String) {
        val (status, body) = ask(id)
        assertEquals(200, status, body)
        assertTrue(answer in body, body)
    }

    suspend fun stop() {
        daemon?.stop()
        client.close()
    }
}
