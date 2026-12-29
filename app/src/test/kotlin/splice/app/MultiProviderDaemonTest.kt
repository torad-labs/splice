// The zero-code multi-provider proof. One daemon, providers defined purely in TOML —
// codex (responses + chatgpt-oauth), grok (responses + api-key, session cache key), openrouter
// (openai-chat + api-key), generic Anthropic passthrough (api-key), and Kimi's built-in API-key
// compatibility path. Dialect selects the arm, auth kind selects credentials, and provider ID owns
// Kimi defaults; the generic vendors still require NO new Kotlin.
package splice.app

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.core.util.HandledFailures
import splice.head.MockChatGptUpstream
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** One request the chat upstream received: where it went and the auth header it carried. */
private data class ChatAsked(val path: String, val authorization: String?)

/** A minimal OpenAI Chat Completions upstream (records the auth header the daemon sent, and where). */
private class ChatUpstream {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"
    val asked = CopyOnWriteArrayList<ChatAsked>()

    init {
        server.executor = pool
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }

    private fun handle(ex: HttpExchange) {
        asked.add(ChatAsked(ex.requestURI.path, ex.requestHeaders.getFirst("Authorization")))
        val _ = ex.requestBody.readBytes() // drain the request; content is irrelevant
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, 0)
        ex.responseBody.write("""data: {"choices":[{"delta":{"content":"hi from chat"}}]}""".toByteArray())
        ex.responseBody.write("\n\n".toByteArray())
        ex.responseBody.write(
            (
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                    """"usage":{"prompt_tokens":3,"completion_tokens":2}}"""
                ).toByteArray(),
        )
        ex.responseBody.write("\n\n".toByteArray())
        HandledFailures.recordResult(runCatching { ex.responseBody.close() }, "test.multi_provider.close_body")
        HandledFailures.recordResult(runCatching { ex.close() }, "test.multi_provider.close_exchange")
    }
}

/** One request an upstream received, whole: its headers (names lowercased) and its body. */
private data class Forwarded(val headers: Map<String, List<String>>, val body: String)

/** An Anthropic Messages upstream that records what the daemon forwarded (campaign claude-head).
 *  Each request is ONE record, appended once it is read in full, to a list the handler threads
 *  share safely. It was two unsynchronized lists appended one after the other, so a test could
 *  pair one turn's headers with another turn's body (gate run 36171410103). */
private class AnthropicUpstream {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val recorded = CopyOnWriteArrayList<Forwarded>()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"
    val forwarded: List<Forwarded> get() = recorded

    init {
        server.executor = pool
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }

    private fun handle(ex: HttpExchange) {
        val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
        recorded.add(Forwarded(headers, ex.requestBody.readBytes().toString(Charsets.UTF_8)))
        ex.responseHeaders.add("Content-Type", "text/event-stream")
        ex.sendResponseHeaders(200, 0)
        val frames = listOf(
            """{"type":"message_start","message":{"usage":{"input_tokens":2}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            """{"type":"message_stop"}""",
        )
        frames.forEach { ex.responseBody.write("data: $it\n\n".toByteArray()) }
        HandledFailures.recordResult(runCatching { ex.responseBody.close() }, "test.multi_provider.close_body")
        HandledFailures.recordResult(runCatching { ex.close() }, "test.multi_provider.close_exchange")
    }
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultiProviderDaemonTest {

    private val codexMock = MockChatGptUpstream()
    private val grokMock = MockChatGptUpstream() // grok is the responses dialect too
    private val chatMock = ChatUpstream()

    // One upstream per Anthropic-dialect provider, so each head's count covers every request that
    // provider made and no other head's turn can land in it.
    private val claudeUpstream = AnthropicUpstream()
    private val neutralUpstream = AnthropicUpstream()
    private val kimiUpstream = AnthropicUpstream()
    private val client = HttpClient(CIO)
    private lateinit var daemon: Daemon
    private lateinit var key: String
    private val controlPort = TestPorts.reserve()
    private val codexPort = TestPorts.reserve()
    private val grokPort = TestPorts.reserve()
    private val chatPort = TestPorts.reserve()
    private val claudePort = TestPorts.reserve()
    private val neutralPort = TestPorts.reserve()
    private val kimiPort = TestPorts.reserve()

    // DR-81: openrouter is the launchable api-key head (the ONE provider with a capture-pattern
    // entry, so its spec carries TokenCaptureSpec) — key file + claude config dir are fields so
    // the launch arm can flip the credential between /launch calls.
    private lateinit var orKeyFile: Path
    private lateinit var orCfgDir: Path

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val codexAuth = tmp.resolve("codex.json")
        Files.writeString(codexAuth, """{"tokens":{"access_token":"codex-tok","account_id":"a","refresh_token":"r"}}""")
        val grokKey = tmp.resolve("grok.json")
        Files.writeString(grokKey, """{"api_key":"xai-daemon-key"}""")
        val orKey = tmp.resolve("or.json")
        Files.writeString(orKey, """{"api_key":"or-daemon-key"}""")
        orKeyFile = orKey
        orCfgDir = tmp.resolve(".claude-openrouter")
        val neutralKey = tmp.resolve("neutral.json")
        Files.writeString(neutralKey, """{"api_key":"neutral-daemon-key"}""")
        val kimiKey = tmp.resolve("kimi.json")
        Files.writeString(kimiKey, """{"api_key":"kimi-daemon-key"}""")
        val statePaths = StatePaths(baseOverride = tmp.resolve("state"))
        key = MgmtKey(statePaths).get()

        daemon = Daemon(
            topology = TopologyLoader.parse(topologyToml(codexAuth, grokKey, orKey, neutralKey, kimiKey)),
            statePaths = statePaths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        runBlocking { daemon.start() }
        awaitListening(controlPort, codexPort, grokPort, chatPort, claudePort, neutralPort, kimiPort)
    }

    // THE POINT: grok + openrouter + neutral are pure TOML vendors — no new Kotlin per vendor.
    private fun topologyToml(
        codexAuth: Path,
        grokKey: Path,
        orKey: Path,
        neutralKey: Path,
        kimiKey: Path,
    ): String = listOf(
        providersToml(codexAuth, grokKey, orKey),
        apiKeyPassthroughProvidersToml(neutralKey, kimiKey),
        headsToml(),
    ).joinToString("\n")

    private fun providersToml(codexAuth: Path, grokKey: Path, orKey: Path): String = """
        [daemon]
        control_port = $controlPort

        [providers.codex]
        dialect = "openai-responses"
        base_url = "${codexMock.baseUrl}"
        auth = { kind = "chatgpt-oauth", file = "${codexAuth.esc()}" }
        quirks = { account_id_header = true, cache_key = "first-message-hash", summary_field = true }
        [[providers.codex.models]]
        id = "gpt-5.6-sol"
        context_window = 272000

        [providers.xai]
        dialect = "openai-responses"
        base_url = "${grokMock.baseUrl}"
        auth = { kind = "api-key", file = "${grokKey.esc()}" }
        quirks = { cache_key = "session-id", summary_field = true }
        [[providers.xai.models]]
        id = "grok-4.5"
        context_window = 1000000

        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "${chatMock.baseUrl}"
        auth = { kind = "api-key", file = "${orKey.esc()}" }
        [[providers.openrouter.models]]
        id = "meta/llama-4"
        context_window = 128000

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "${claudeUpstream.baseUrl}"
        auth = { kind = "client" }
        extra_headers = { anthropic-version = "2023-06-01" }
        [[providers.anthropic.models]]
        id = "claude-fable-5"
        context_window = 200000
    """.trimIndent()

    private fun apiKeyPassthroughProvidersToml(neutralKey: Path, kimiKey: Path): String = """
        [providers.neutral]
        dialect = "anthropic-passthrough"
        base_url = "${neutralUpstream.baseUrl}"
        auth = { kind = "api-key", file = "${neutralKey.esc()}" }
        extra_headers = { X-Vendor = "neutral" }
        [[providers.neutral.models]]
        id = "vendor-model"
        context_window = 128000

        [providers.kimi]
        dialect = "anthropic-passthrough"
        base_url = "${kimiUpstream.baseUrl}"
        auth = { kind = "api-key", file = "${kimiKey.esc()}" }
        [[providers.kimi.models]]
        id = "kimi-model"
        context_window = 128000
    """.trimIndent()

    private fun headsToml(): String = """
        [heads.claudex]
        provider = "codex"
        port = $codexPort
        discovery_prefix = "claude-codex--"
        pinned_model = "gpt-5.6-sol"

        [heads.grok]
        provider = "xai"
        port = $grokPort
        discovery_prefix = "claude-grok--"
        pinned_model = "grok-4.5"

        [heads.openrouter]
        provider = "openrouter"
        port = $chatPort
        discovery_prefix = "claude-openrouter--"
        pinned_model = "meta/llama-4"
        claude = { command = "claude-openrouter", config_dir = "${orCfgDir.esc()}" }

        [heads.claude-splice]
        provider = "anthropic"
        port = $claudePort
        discovery_prefix = "claude-splice--"
        pinned_model = "claude-fable-5"

        [heads.neutral]
        provider = "neutral"
        port = $neutralPort
        discovery_prefix = "claude-neutral--"
        pinned_model = "vendor-model"

        [heads.kimi-api]
        provider = "kimi"
        port = $kimiPort
        discovery_prefix = "claude-kimi--"
        pinned_model = "kimi-model"
    """.trimIndent()

    @AfterAll
    fun tearDown() {
        runBlocking { daemon.stop() }
        client.close()
        codexMock.stop()
        grokMock.stop()
        chatMock.stop()
        claudeUpstream.stop()
        neutralUpstream.stop()
        kimiUpstream.stop()
    }

    // DR-81 redo (codex gap): the WIRING must be pinned end-to-end, not just LaunchService's gate —
    // ManagedHeadFactory's KeyPresenceProbe must read the wired credential LIVE (not compute once
    // at boot) and LaunchRoutes must reread it per /launch. The observable is the materialized
    // settings.json: armed launches install the paste-your-key advertiser hook, disarmed ones must
    // not (writeSettings rebuilds hooks per materialize, so the entry cannot linger).
    @Test
    fun `launch rereads api-key presence from the live credential on every request`() = runBlocking {
        suspend fun launchThenSettings(): String {
            val r = client.post("http://127.0.0.1:$controlPort/launch/openrouter") {
                header("Authorization", "Bearer $key")
            }
            assertEquals(200, r.status.value, r.bodyAsText())
            return Files.readString(orCfgDir.resolve("settings.json"))
        }
        // Boot wrote the key: the first launch must NOT arm the capture advertiser (a compliant
        // paste would overwrite the working credential).
        assertFalse(
            launchThenSettings().contains("splice-keysetup-hook"),
            "key present must disarm the paste-your-key advertiser",
        )
        // `splice key unset` without reboot: the very next launch re-arms.
        Files.delete(orKeyFile)
        assertTrue(
            launchThenSettings().contains("splice-keysetup-hook"),
            "key removal must re-arm the advertiser on the next launch, no daemon reboot",
        )
        // `splice key set` promises live pickup: the next launch disarms again.
        Files.writeString(orKeyFile, """{"api_key":"or-daemon-key"}""")
        assertFalse(
            launchThenSettings().contains("splice-keysetup-hook"),
            "key set must disarm the very next launch — the probe is a live read, never boot-frozen",
        )
    }

    @Test
    fun `all three TOML-defined heads are assembled and reachable`() = runBlocking {
        for (p in listOf(codexPort, grokPort, chatPort)) {
            assertTrue(client.get("http://127.0.0.1:$p/health").bodyAsText().contains("\"ok\":true"), "head on $p")
        }
        val heads = client.get("http://127.0.0.1:$controlPort/api/heads") {
            header("Authorization", "Bearer $key")
        }.bodyAsText()
        assertTrue(heads.contains("claudex") && heads.contains("grok") && heads.contains("openrouter"))
        assertTrue(heads.contains("chatgpt-oauth")) // codex authKind
        assertTrue(heads.contains("api-key")) // grok + openrouter authKind
    }

    @Test
    fun `the openrouter head is wired as openai-chat, its turn hits the chat upstream with its key`() = runBlocking {
        val before = chatMock.asked.size
        val sse = client.post("http://127.0.0.1:$chatPort/v1/messages") {
            header("Content-Type", "application/json")
            header("Authorization", "Bearer $key")
            setBody(
                """{"model":"claude-openrouter--meta/llama-4","stream":true,"max_tokens":100,
                    "messages":[{"role":"user","content":"hi"}]}""",
            )
        }.bodyAsText()
        assertTrue(sse.contains("hi from chat")) // the chat translator drove the turn
        assertTrue(sse.contains("event: message_stop"))
        // The turn itself carries openrouter's api key, not codex's; the daemon's other requests are not this turn.
        val turns = chatMock.asked.drop(before).filter { it.path.endsWith("/chat/completions") }
        assertEquals(setOf("Bearer or-daemon-key"), turns.map { it.authorization }.toSet())
    }

    @Test
    fun `the grok head was wired with api-key auth against the responses dialect`() = runBlocking {
        val sse = client.post("http://127.0.0.1:$grokPort/v1/messages") {
            header("Content-Type", "application/json")
            header("Authorization", "Bearer $key")
            header("x-claude-code-session-id", "sess-daemon")
            setBody(
                """{"model":"claude-grok--grok-4.5","stream":true,
                    "system":"You are a test. SCENARIO:basic","messages":[{"role":"user","content":"go"}]}""",
            )
        }.bodyAsText()
        assertTrue(sse.contains("ok after auth"))
        assertTrue(grokMock.upstreamAuths.any { it.second == "Bearer xai-daemon-key" }) // grok api key
        assertTrue(grokMock.upstreamBodies.last().second.contains("claude-grok:sess-daemon")) // session cache key
    }
    // ── the claude head, end to end through a REAL daemon (campaign claude-head, CH-10) ────────
    //
    // The sharpest form of this file's own claim: a head whose upstream is Anthropic itself,
    // added with no Kotlin at all — no provider class, no auth wiring, no quirks — and serving on
    // the CALLER's credential rather than one splice holds.

    @Test
    fun `the claude head serves a turn on the caller's own credential`() = runBlocking {
        val before = claudeUpstream.forwarded.size
        val body = client.post("http://127.0.0.1:$claudePort/v1/messages") {
            // deliberately NOT the mgmt key: this head has no splice-held credential to present
            header("Authorization", "Bearer callers-own-credential")
            header("anthropic-beta", "oauth-2025-04-20")
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-splice--claude-fable-5","max_tokens":16,""" +
                    """"messages":[{"role":"user","content":"hi"}],"stream":true}""",
            )
        }.bodyAsText()
        assertTrue(body.contains("hi"), body)

        assertEquals(before + 1, claudeUpstream.forwarded.size, "one turn must produce one upstream request")
        val sent = claudeUpstream.forwarded[before].headers
        // the caller's credential rode through, exactly once
        assertTrue(sent["authorization"] == listOf("Bearer callers-own-credential"), sent.toString())
        assertTrue(sent["anthropic-beta"] == listOf("oauth-2025-04-20"), sent.toString())
        assertTrue(sent["anthropic-version"] == listOf("2023-06-01"), sent.toString())
        // and none of Kimi's vendor identity leaked onto a non-Kimi provider ID
        assertTrue(sent.keys.none { it.startsWith("x-msh-") }, sent.keys.toString())
        assertTrue(sent["user-agent"].orEmpty().none { it.contains("KimiCLI") }, sent.toString())
    }

    @Test
    fun `generic api-key passthrough keeps vendor headers neutral`() = runBlocking {
        val before = neutralUpstream.forwarded.size
        val body = client.post("http://127.0.0.1:$neutralPort/v1/messages") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-neutral--vendor-model","max_tokens":16,""" +
                    """"messages":[{"role":"user","content":[{"type":"text","text":"hi",""" +
                    """"cache_control":{"type":"ephemeral"}}]}],"stream":true}""",
            )
        }.bodyAsText()
        assertTrue(body.contains("hi"), body)

        assertEquals(before + 1, neutralUpstream.forwarded.size)
        val (sent, sentBody) = neutralUpstream.forwarded[before]
        assertEquals(listOf("Bearer neutral-daemon-key"), sent["authorization"])
        assertEquals(listOf("neutral"), sent["x-vendor"])
        assertTrue(sent["anthropic-version"].isNullOrEmpty(), sent.toString())
        assertTrue(sent.keys.none { it.startsWith("x-msh-") }, sent.keys.toString())
        assertTrue(sent["user-agent"].orEmpty().none { it.contains("KimiCLI") }, sent.toString())
        assertTrue(sentBody.contains("cache_control"), sentBody)
    }

    @Test
    fun `kimi api-key passthrough retains Moonshot identity headers`() = runBlocking {
        val before = kimiUpstream.forwarded.size
        val body = client.post("http://127.0.0.1:$kimiPort/v1/messages") {
            header("Authorization", "Bearer $key")
            header("Content-Type", "application/json")
            setBody(
                """{"model":"claude-kimi--kimi-model","max_tokens":16,""" +
                    """"messages":[{"role":"user","content":[{"type":"text","text":"hi",""" +
                    """"cache_control":{"type":"ephemeral"}}]}],"stream":true}""",
            )
        }.bodyAsText()
        assertTrue(body.contains("hi"), body)

        assertEquals(before + 1, kimiUpstream.forwarded.size)
        val (sent, sentBody) = kimiUpstream.forwarded[before]
        assertEquals(listOf("Bearer kimi-daemon-key"), sent["authorization"])
        assertEquals(listOf("2023-06-01"), sent["anthropic-version"])
        assertEquals(listOf("KimiCLI/1.5"), sent["user-agent"])
        assertEquals(listOf("splice"), sent["x-msh-platform"])
        assertTrue(!sentBody.contains("cache_control"), sentBody)
    }
}

private fun Path.esc() = toString().replace("\\", "/")
