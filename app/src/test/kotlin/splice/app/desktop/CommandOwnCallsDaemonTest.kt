// A session a provider's command started keeps its own calls on that provider. Claude Code names a subagent's "haiku"
// as a bare Claude id, which another provider may serve: until Dec 29, 2026 such a subagent of a `claude-grok` session
// ran on Anthropic. Driven as the session does it: the launch recipe's environment, then turns at the gateway, on a
// daemon over two recording providers, before and after a restart.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class CommandOwnCallsDaemonTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()
    private val anthropicPort = TestPorts.reserve()
    private val grokPort = TestPorts.reserve()

    @Test
    fun `a command session's subagents and titles stay on its provider, also after a restart`(@TempDir tmp: Path) {
        RecordingProvider(listOf("claude-opus-5-5", "claude-haiku-5-5")).use { anthropic ->
            RecordingProvider(listOf("grok-4.7", "grok-mini")).use { xai ->
                fixtureHome(tmp) { drive(tmp, toml(tmp, anthropic.baseUrl, xai.baseUrl), anthropic, xai) }
            }
        }
        client.close()
    }

    private fun drive(tmp: Path, toml: String, anthropic: RecordingProvider, xai: RecordingProvider) = runBlocking {
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"), envReader = EnvReader { null })
        val mgmt = MgmtKey(statePaths).get()
        val id = UUID.randomUUID().toString()
        val started = daemon(toml, statePaths)
        val commands = try {
            // the head's own command, and a door command on the same provider
            val launched = listOf("claude-grok", "acme").map { launch(mgmt, it) }
            launched.forEach { session ->
                ask(session, UUID.randomUUID().toString(), "title-${session.command}", tools = false)
                ask(session, id, "agent-${session.command}", agent = "a1")
            }
            // `claude` is the person's own command: a subagent's Claude model runs on the provider that serves it
            ask(launch(mgmt, "claude-splice"), UUID.randomUUID().toString(), "plain", agent = "a2")
            launched
        } finally {
            started.stop()
        }
        val restarted = daemon(toml, statePaths)
        try {
            commands.forEach { ask(it, id, "resumed-${it.command}", agent = "a3") }
        } finally {
            restarted.stop()
        }
        val own = listOf("title-claude-grok", "agent-claude-grok", "title-acme", "agent-acme", "resumed-claude-grok", "resumed-acme")
        assertEquals(own.associateWith { "grok-mini" }, own.associateWith(xai::ran))
        assertEquals(emptyList<String>(), own.filter { anthropic.ran(it) != null })
        assertEquals("claude-haiku-5-5", anthropic.ran("plain"))
    }

    private suspend fun daemon(toml: String, statePaths: StatePaths): Daemon {
        val daemon = Daemon(
            topology = TopologyLoader.parse(toml),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        daemon.start()
        awaitListening(controlPort, anthropicPort, grokPort)
        return daemon
    }

    private data class Launched(val command: String, val token: String, val headers: List<Pair<String, String>>)

    private suspend fun launch(mgmt: String, command: String): Launched {
        val response = client.post("http://127.0.0.1:$controlPort/launch/$command") {
            header("Authorization", "Bearer $mgmt")
            header("Content-Type", "application/json")
            setBody("""{"args":[]}""")
        }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        val env = json.parseToJsonElement(body).jsonObject.getValue("env").jsonObject
        val headers = env["ANTHROPIC_CUSTOM_HEADERS"]?.jsonPrimitive?.content.orEmpty().lines()
            .filter(String::isNotBlank).map { it.substringBefore(':') to it.substringAfter(':').trim() }
        return Launched(command, env.getValue("ANTHROPIC_AUTH_TOKEN").jsonPrimitive.content, headers)
    }

    /** The haiku request Claude Code sends in [session]: a subagent's with [agent], a title's with no [tools]. */
    private suspend fun ask(
        launched: Launched,
        session: String,
        marker: String,
        agent: String? = null,
        tools: Boolean = true,
    ) {
        val offered = if (tools) ""","tools":[{"name":"Read","input_schema":{"type":"object"}}]""" else ""
        val response = client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer ${launched.token}")
            header("Content-Type", "application/json")
            header("anthropic-version", "2023-06-01")
            header("x-claude-code-session-id", session)
            agent?.let { header("x-claude-code-agent-id", it) }
            launched.headers.forEach { (name, value) -> header(name, value) }
            setBody(
                """{"model":"claude-haiku-5-5","max_tokens":64,"stream":false,""" +
                    """"messages":[{"role":"user","content":"$marker"}]$offered}""",
            )
        }
        assertEquals(200, response.status.value, response.bodyAsText())
    }

    private fun fixtureHome(tmp: Path, block: () -> Unit) {
        val home = Files.createDirectories(tmp.resolve("home"))
        UserHome.within(home) { DesktopFixtures.within(tmp.resolve("etc/managed-settings.json"), block) }
    }

    private fun toml(tmp: Path, anthropicBase: String, xaiBase: String): String {
        val key = tmp.resolve("key.json").also { Files.writeString(it, """{"api_key":"sk-fixture"}""") }
            .toString().replace("\\", "/")
        return """
            [daemon]
            control_port = $controlPort

            [providers.anthropic]
            dialect = "anthropic-passthrough"
            base_url = "$anthropicBase"
            auth = { kind = "api-key", file = "$key" }

            [providers.xai]
            dialect = "anthropic-passthrough"
            base_url = "$xaiBase"
            auth = { kind = "api-key", file = "$key" }
            model_slots = { haiku = "grok-mini" }

            [heads.anthropic]
            provider = "anthropic"
            port = $anthropicPort
            discovery_prefix = "claude-anthropic--"
            pinned_model = "claude-opus-5-5"
            claude = { command = "claude-anthropic" }

            [heads.grok]
            provider = "xai"
            port = $grokPort
            discovery_prefix = "claude-grok--"
            pinned_model = "grok-4.7"
            claude = { command = "claude-grok" }

            [door.commands.acme]
            provider = "xai"
        """.trimIndent()
    }
}

/** A provider on loopback that lists [models] and records, for each turn, the model it was asked to run. */
private class RecordingProvider(models: List<String>) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val turns = CopyOnWriteArrayList<String>()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        val listing = models.joinToString(",", """{"data":[""", "]}") { """{"id":"$it"}""" }
        val events = listOf(
            """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"m",""" +
                """"content":[],"usage":{"input_tokens":1,"output_tokens":0}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            """{"type":"message_stop"}""",
        )
        val reply = events.joinToString("") { data ->
            val type = Json.parseToJsonElement(data).jsonObject.getValue("type").jsonPrimitive.content
            "event: $type\ndata: $data\n\n"
        }
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val turn = exchange.requestMethod == "POST"
            if (turn) turns += body
            val answer = (if (turn) reply else listing).toByteArray()
            exchange.responseHeaders.add("Content-Type", if (turn) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    /** The model the turn carrying [marker] asked for, or null when this provider never saw it. */
    fun ran(marker: String): String? = turns.firstOrNull { "\"$marker\"" in it }
        ?.let { Json.parseToJsonElement(it).jsonObject.getValue("model").jsonPrimitive.content }

    override fun close() = server.stop(0)
}
