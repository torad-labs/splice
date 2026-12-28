// A fresh install with Claude Code already signed in: the daemon boots a Claude provider with no head, lists its
// models from Claude Code's own login, serves a door turn on it, and turns Desktop gateway mode on with that model.
package splice.app.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.accounts.claude.ClaudeAccountIdentity
import splice.app.Daemon
import splice.app.DaemonStartup
import splice.auth.claude.ClaudeCredentialProfiles
import splice.auth.claude.ClaudeLoginLocations
import splice.core.auth.CredentialKey
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.lifecycle.seatd.RuntimeFixture
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val NATIVE_MODEL = "claude-opus-5-5"
private const val NATIVE_SAYS = "native-ok"
private const val NATIVE_TOKEN = "synthetic-native-token"

private class NativeMessagesProvider {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"
    val modelRequests = CopyOnWriteArrayList<String>()
    val turnRequests = CopyOnWriteArrayList<String>()

    init {
        server.executor = pool
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        val body = ex.requestBody.readBytes().decodeToString()
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
        val path = ex.requestURI.path
        when {
            ex.requestMethod == "GET" && path.endsWith("/models") -> {
                modelRequests += auth
                reply(ex, JSON, """{"data":[{"id":"$NATIVE_MODEL","display_name":"Claude Opus 5.5"}]}""")
            }
            ex.requestMethod == "POST" && path.endsWith("/messages") -> {
                turnRequests += auth
                turn(ex, body)
            }
            else -> reply(ex, "text/plain", "not found", 404)
        }
    }

    private fun turn(ex: HttpExchange, body: String) {
        if (""""stream":true""" in body.replace(" ", "")) {
            reply(ex, STREAM, streamed())
        } else {
            reply(
                ex,
                JSON,
                """{"id":"msg_native","type":"message","role":"assistant","model":"$NATIVE_MODEL",""" +
                    """"content":[{"type":"text","text":"$NATIVE_SAYS"}],"stop_reason":"end_turn",""" +
                    """"stop_sequence":null,"usage":{"input_tokens":2,"output_tokens":1}}""",
            )
        }
    }

    private fun streamed(): String = listOf(
        "message_start" to """{"type":"message_start","message":{"id":"msg_native","type":"message",""" +
            """"role":"assistant","model":"$NATIVE_MODEL","content":[],"stop_reason":null,""" +
            """"usage":{"input_tokens":2,"output_tokens":0}}}""",
        "content_block_start" to """{"type":"content_block_start","index":0,""" +
            """"content_block":{"type":"text","text":""}}""",
        "content_block_delta" to """{"type":"content_block_delta","index":0,""" +
            """"delta":{"type":"text_delta","text":"$NATIVE_SAYS"}}""",
        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},""" +
            """"usage":{"output_tokens":1}}""",
        "message_stop" to """{"type":"message_stop"}""",
    ).joinToString("") { (name, json) -> "event: $name\ndata: $json\n\n" }

    private fun reply(ex: HttpExchange, type: String, text: String, status: Int = 200) {
        val bytes = text.toByteArray()
        ex.responseHeaders.add("Content-Type", type)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

private class GatewayContext(
    val tmp: Path,
    val provider: NativeMessagesProvider,
    val port: Int,
    state: Path,
    val key: String,
) {
    val home: Path = Files.createDirectories(tmp.resolve("home"))
    val xdg: Path = Files.createDirectories(tmp.resolve("config"))
    val credentials: Path = home.resolve(".claude/.credentials.json")
    val original: String = """{"claudeAiOauth":{"accessToken":"$NATIVE_TOKEN","refreshToken":"must-not-be-used",""" +
        """"expiresAt":4102444800000}}"""
    private val fixture = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to xdg.toString(),
        "SPLICE_STATE_DIR" to state.toString(),
    )
    val fixtureEnv = EnvReader { fixture[it] }
    val statePaths = StatePaths(baseOverride = state, envReader = fixtureEnv)
    val toml: String = """
        [daemon]
        control_port = $port
        [providers.$key]
        dialect = "anthropic-passthrough"
        base_url = "${provider.baseUrl}"
        auth = { kind = "client" }
        [providers.$key.overrides]
        quotaPoll = "off"
    """.trimIndent() + "\n"
    val config: Path = home.resolve("splice.toml").also { Files.writeString(it, toml) }

    fun writeNativeLogin() {
        RuntimeFixture.install(home)
        Files.createDirectories(credentials.parent)
        Files.writeString(credentials, original)
        val key = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $NATIVE_TOKEN")))
        ClaudeCredentialProfiles(statePaths.stateDir, {}).observed(
            key,
            ClaudeAccountIdentity("native-account", "native@example.invalid"),
        )
    }
}

class ClaudeNativeGatewayDaemonTest {
    private val client = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun `a signed-in Claude Code login serves the gateway and Desktop without a second sign-in`(@TempDir tmp: Path) {
        verifyLayout(tmp, tmp.resolve("home/.splice/state"))
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun `moving state keeps the native login and Desktop profile under HOME`(@TempDir tmp: Path) {
        verifyLayout(tmp, tmp.resolve("volume/splice/state"))
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun `a provider named anthropic owns the native login for both discovery and turns`(@TempDir tmp: Path) {
        verifyLayout(tmp, tmp.resolve("home/.splice/state"), "anthropic")
    }

    private fun verifyLayout(tmp: Path, state: Path, key: String = "claude") {
        val provider = NativeMessagesProvider()
        try {
            verifyGateway(GatewayContext(tmp, provider, controlPort, state, key))
        } finally {
            provider.stop()
            client.close()
        }
    }

    private fun verifyGateway(ctx: GatewayContext) {
        ctx.writeNativeLogin()
        UserHome.within(ctx.home) {
            DesktopFixtures.within(ctx.tmp.resolve("etc/managed-settings.json")) {
                runBlocking { runGateway(ctx) }
            }
        }
    }

    private suspend fun runGateway(ctx: GatewayContext) {
        val state = ctx.statePaths
        val mgmt = MgmtKey(state).get()
        val terminal = FileHeldKey(state.terminalKeyFile, "splice-terminal-", "claude", "", {}).get()
        val logged = CopyOnWriteArrayList<String>()
        val daemon = Daemon(
            topology = TopologyLoader.parse(ctx.toml),
            statePaths = state,
            log = { logged += it },
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
            topologyPath = ctx.config,
            // Trust only this test server as Anthropic; normal installs must never trust arbitrary loopback URLs.
            startup = DaemonStartup(claudeLogins = ClaudeLoginLocations(state, ctx.provider.baseUrl)),
        )
        daemon.start()
        try {
            awaitDaemon(logged)
            verifyModelsAndTurn(ctx, mgmt, terminal)
            verifyAccounts(mgmt, ctx.key)
            verifyDesktop(ctx, mgmt)
        } finally {
            daemon.stop()
        }
        assertEquals(ctx.original, Files.readString(ctx.credentials), "Claude Code's login file is never rewritten")
        assertFalse(Files.exists(state.stateDir.resolve("claude-accounts")), "the native login is never copied")
    }

    private suspend fun awaitDaemon(logged: List<String>) {
        runCatching { awaitListening(controlPort) }
            .getOrElse {
                throw AssertionError("${it.message}; daemon log:\n${logged.joinToString("")}", it)
            }
    }

    private suspend fun verifyModelsAndTurn(ctx: GatewayContext, mgmt: String, terminal: String) {
        val catalog = get(mgmt, "/api/models")
        assertTrue(
            NATIVE_MODEL in catalog,
            "the published catalog carries the native login's model: $catalog",
        )
        val listed = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
            header("Authorization", "Bearer $terminal")
        }
        val listedBody = listed.bodyAsText()
        assertEquals(200, listed.status.value, listedBody)
        val model = json.parseToJsonElement(listedBody).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.str("id") }
            .single { NATIVE_MODEL in it }
        val answer = client.post("http://127.0.0.1:$controlPort/door/v1/messages") {
            header("Authorization", "Bearer $terminal")
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "native-gateway")
            setBody(
                """{"model":"$model","max_tokens":64,"stream":false,""" +
                    """"messages":[{"role":"user","content":"hello"}]}""",
            )
        }
        val body = answer.bodyAsText()
        assertEquals(200, answer.status.value, body)
        assertTrue(NATIVE_SAYS in body, body)
        assertTrue(
            ctx.provider.turnRequests.any { it == "Bearer $NATIVE_TOKEN" },
            "the turn ran on the native login",
        )
        assertTrue(
            ctx.provider.modelRequests.any { it == "Bearer $NATIVE_TOKEN" },
            "the model list was asked for on the native login",
        )
    }

    /** Accounts lists the login the provider is serving on, once, though no head carries it. */
    private suspend fun verifyAccounts(mgmt: String, provider: String) {
        val body = get(mgmt, "/api/accounts")
        val row = json.parseToJsonElement(body).jsonObject.getValue("accounts").jsonArray.single().jsonObject
        assertEquals(provider, row.str("provider"), body)
        assertEquals(provider, row.getValue("heads").jsonArray.single().jsonPrimitive.content, body)
        assertEquals("native:claude", row.str("selector_key"), body)
        assertEquals("claude", row.getValue("login_place").jsonObject.str("id"), body)
        assertEquals("true", row.str("available"), body)
        assertEquals(JsonNull, row["refusal"], body)
    }

    private suspend fun verifyDesktop(ctx: GatewayContext, mgmt: String) {
        val on = post(mgmt, "/api/desktop/on", """{}""")
        assertTrue(on.str("said").contains("Claude (Splice) gateway mode is on"), on.toString())
        val root = if (System.getProperty("os.name").startsWith("Mac")) {
            ctx.home.resolve("Library/Application Support")
        } else {
            ctx.xdg
        }
        val file = root.resolve("claude-splice/Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json")
        val written = json.parseToJsonElement(Files.readString(file)).jsonObject
        val models = written.getValue("inferenceModels").jsonArray.map { it.jsonObject.str("name") }
        assertTrue(models.any { NATIVE_MODEL in it }, models.toString())
    }

    private suspend fun get(key: String, path: String): String {
        val response = client.get("http://127.0.0.1:$controlPort$path") { header("Authorization", "Bearer $key") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return body
    }

    private suspend fun post(key: String, path: String, body: String): JsonObject {
        val response = client.post("http://127.0.0.1:$controlPort$path") {
            header("Authorization", "Bearer $key")
            setBody(body)
        }
        val text = response.bodyAsText()
        assertEquals(200, response.status.value, text)
        return json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

private const val JSON = "application/json"
private const val STREAM = "text/event-stream"
