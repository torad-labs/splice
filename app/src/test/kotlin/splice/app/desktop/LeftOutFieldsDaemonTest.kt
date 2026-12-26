// NEW: one real daemon whose providers still have a `[heads.<key>]`. A turn that runs without a field splice does not
// know tells its session to run `splice doctor`, which reads GET /api/gateway: a turn that came in on the head's own
// port has to be there too. A head that refuses such turns has to name its own table, which beats every other place.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.daemonclient.gateway.GatewayLineupJson
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

class LeftOutFieldsDaemonTest {
    private val client = HttpClient(CIO)
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val controlPort = TestPorts.reserve()
    private val openPort = TestPorts.reserve()
    private val strictPort = TestPorts.reserve()
    private val open = FormatProvider(Format.CHAT, "open-1", "open-ok")
    private val strict = FormatProvider(Format.CHAT, "strict-1", "strict-ok")

    @TempDir
    lateinit var tmp: Path

    private val statePaths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }
    private val door by lazy { "http://127.0.0.1:$controlPort/door" }
    private val terminal by lazy { FileHeldKey(statePaths.terminalKeyFile, "splice-terminal-", "claude", "", {}).get() }
    private val session by lazy { TurnKey(MgmtKey(statePaths)).get() }

    @Test
    fun `a field left out on a head's own port is listed on its provider beside the gateway's`() = running {
        val onHead = post("http://127.0.0.1:$openPort", session, "legacy-open--open-1", """"sampling_seed":7,""")
        assertEquals(200, onHead.first, onHead.second)
        assertTrue("`sampling_seed`" in onHead.second && "splice doctor" in onHead.second, onHead.second)
        assertEquals(mapOf("sampling_seed" to 1L), leftOut("open"))

        val onDoor = post(door, terminal, "claude-open--open-1", """"sampling_seed":7,""")
        assertEquals(200, onDoor.first, onDoor.second)
        assertEquals(mapOf("sampling_seed" to 2L), leftOut("open"))
        assertEquals(emptyMap<String, Long>(), leftOut("strict"), "another provider's list is its own")
    }

    @Test
    fun `a head that refuses such turns names its own table, and still runs a turn it knows`() = running {
        val head = "http://127.0.0.1:$strictPort"
        val onHead = post(head, session, "legacy-strict--strict-1", """"sampling_seed":7,""")
        assertEquals(400, onHead.first, onHead.second)
        assertTrue("under [heads.claude-strict.overrides] in splice.toml" in onHead.second, onHead.second)

        // The provider says nothing, so the gateway takes the head's value, and the provider's table overrules it.
        val onDoor = post(door, terminal, "claude-strict--strict-1", """"sampling_seed":7,""")
        assertEquals(400, onDoor.first, onDoor.second)
        assertTrue("under [providers.strict.overrides] in splice.toml" in onDoor.second, onDoor.second)
        assertTrue(strict.turns.isEmpty(), "a refused turn reached the provider")

        val known = post(head, session, "legacy-strict--strict-1", "")
        assertEquals(200, known.first, known.second)
        assertTrue("strict-ok" in known.second, known.second)
    }

    /** What `splice doctor` reads of [provider]: each field to the turns that ran without it. */
    private suspend fun leftOut(provider: String): Map<String, Long>? {
        val answer = client.get("http://127.0.0.1:$controlPort/api/gateway") {
            header("Authorization", "Bearer ${MgmtKey(statePaths).get()}")
        }.bodyAsText()
        return checkNotNull(GatewayLineupJson().parse(answer)) { answer }.owning(provider)?.leftOutFields
    }

    /** A session's own streaming turn at [url], which carries a tool as every one Claude Code sends does. */
    private suspend fun post(url: String, key: String, model: String, field: String): Pair<Int, String> {
        val response = client.post("$url/v1/messages") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "left-out-$model")
            setBody(
                """{"model":"$model","max_tokens":64,"stream":true,$field""" +
                    """"tools":[{"name":"lookup","input_schema":{"type":"object"}}],""" +
                    """"messages":[{"role":"user","content":"hello"}]}""",
            )
        }
        return response.status.value to response.bodyAsText()
    }

    private fun running(checks: suspend () -> Unit): Unit = runBlocking {
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml()),
            statePaths = statePaths,
            log = { logged.add(it) },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        try {
            daemon.start()
            listOf(controlPort, openPort, strictPort).forEach { port ->
                runCatching { awaitListening(port) }
                    .getOrElse { throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it) }
            }
            checks()
        } finally {
            daemon.stop()
            listOf(open, strict).forEach(FormatProvider::stop)
            client.close()
        }
    }

    private fun toml(): String = buildString {
        appendLine("[daemon]\ncontrol_port = $controlPort\n")
        appendLine(provider("open", open))
        appendLine(provider("strict", strict))
        appendLine(head("open", openPort))
        appendLine(head("strict", strictPort))
        appendLine("[heads.claude-strict.overrides]\nleaveOutUnknownFields = \"false\"")
    }

    private fun head(provider: String, port: Int) = """
        [heads.claude-$provider]
        provider = "$provider"
        port = $port
        discovery_prefix = "legacy-$provider--"
        pinned_model = "$provider-1"
        claude = { command = "claude-$provider" }
    """.trimIndent()

    private fun provider(name: String, server: FormatProvider): String {
        val file = tmp.resolve("$name.json").also { Files.writeString(it, """{"api_key":"fixture-$name"}""") }
        return """
            [providers.$name]
            dialect = "openai-chat"
            base_url = "${server.baseUrl}"
            auth = { kind = "api-key", file = "${file.toString().replace("\\", "/")}" }
            [[providers.$name.models]]
            id = "$name-1"
            context_window = 200000
        """.trimIndent()
    }
}
