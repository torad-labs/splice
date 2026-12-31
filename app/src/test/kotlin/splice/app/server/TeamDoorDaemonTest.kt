// gateway-no-heads: the keyed team door on a real daemon with no head at all (docs/specs/server-mode.md, and
// .git/campaign/gateway-no-heads.json). A team member's key opens `/door/v1/...` on the server's listener; the turn is
// served by the provider its model names, and what is the server's holds on that provider, however the client wrote the
// selector: a person whose allowlist names `alpha` is served on alpha and refused, with a 403 that names the provider and
// nothing sent to it, on beta, whether they asked beta's model by its own selector or by an old prefix the gateway reads
// as beta's. Without a key nothing is answered.
package splice.app.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.client.SESSION_HEADER
import splice.core.testing.TestPorts
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TeamDoorDaemonTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private val beta = FormatProvider(Format.CHAT, "beta-1", "beta-ok")
    private lateinit var daemon: ServerModeDaemon
    private lateinit var everything: String
    private lateinit var alphaOnly: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        daemon = ServerModeDaemon(tmp, toml(tmp), control, listen)
        runBlocking { daemon.start() }
        everything = daemon.command("key", "create", "--person", "ola@example.com")
        alphaOnly = daemon.command("key", "create", "--person", "kim@example.com")
        daemon.command("person", "set", "kim@example.com", "--commands", "alpha")
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::daemon.isInitialized) runBlocking { daemon.stop() }
        } finally {
            alpha.stop()
            beta.stop()
            http.close()
        }
    }

    private fun door(
        path: String,
        body: String?,
        key: String?,
        tag: String? = null,
        session: String? = null,
    ): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/door/v1/$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
        key?.let { request.header("Authorization", "Bearer $it") }
        session?.let { request.header(SESSION_HEADER, it) }
        tag?.let { request.header("x-team-tag", it) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun turn(selector: String, key: String?, tag: String? = null): HttpResponse<String> {
        val body = """{"model":"$selector","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}"""
        return door("messages", body, key, tag)
    }

    private fun models(key: String): List<String> =
        json.parseToJsonElement(door("models", null, key).body()).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }

    @Test
    fun `team members sharing a session header cannot move each other with sends or denied requests`() {
        fun send(model: String, key: String, text: String): HttpResponse<String> {
            val body = """{"model":"$model","max_tokens":32,"messages":[{"role":"user","content":"$text"}]}"""
            return door("messages", body, key, session = "same-team-header")
        }

        assertEquals(200, send("claude-beta--beta-1", everything, "first").statusCode())
        assertEquals(200, send("claude-alpha--alpha-1", alphaOnly, "second").statusCode())
        val betaTurn = send("haiku", everything, "third")
        assertEquals(403, send("claude-beta--beta-1", alphaOnly, "fourth").statusCode())
        val alphaTurn = send("haiku", alphaOnly, "fifth")
        assertTrue("beta-ok" in betaTurn.body(), betaTurn.body())
        assertTrue("alpha-ok" in alphaTurn.body(), alphaTurn.body())
    }

    @Test
    fun `a person with no allowlist is served on every provider the server serves, with no head`() {
        val onAlpha = turn("claude-alpha--alpha-1", everything)
        assertEquals(200, onAlpha.statusCode(), onAlpha.body())
        assertTrue("alpha-ok" in onAlpha.body(), onAlpha.body())
        val onBeta = turn("claude-beta--beta-1", everything)
        assertEquals(200, onBeta.statusCode(), onBeta.body())
        assertTrue("beta-ok" in onBeta.body(), onBeta.body())
        val named = json.parseToJsonElement(onBeta.body()).jsonObject.getValue("model").jsonPrimitive.content
        assertEquals("claude-beta--beta-1", named, "the reply names the model as the server's list does")
        assertEquals(listOf("claude-alpha--alpha-1", "claude-beta--beta-1"), models(everything))
    }

    @Test
    fun `a person's allowlist holds on the provider the selector names, an old prefix included, and reaches nothing`() {
        val sent = beta.turns.size
        val allowed = turn("claude-alpha--alpha-1", alphaOnly)
        assertEquals(200, allowed.statusCode(), allowed.body())
        for (selector in listOf("claude-beta--beta-1", "zeta--beta-1")) {
            val refused = turn(selector, alphaOnly)
            assertEquals(403, refused.statusCode(), refused.body())
            assertTrue("beta" in refused.body(), "the refusal names the provider: ${refused.body()}")
        }
        assertEquals(sent, beta.turns.size, "a refused provider is sent nothing")
        assertEquals(listOf("claude-alpha--alpha-1"), models(alphaOnly))
    }

    @Test
    fun `a turn carries the team key to no provider, and each provider is called with its own`() {
        val before = alpha.turns.size
        assertTrue(everything.startsWith("team_"))
        assertEquals(200, turn("claude-alpha--alpha-1", everything, "tag=$everything").statusCode())
        val seen = alpha.turns[before]
        assertTrue("alpha-secret-key" in seen.everything, "alpha is called with its own key")
        assertFalse(everything in seen.everything, "the team key goes no further")
        assertFalse("beta-secret-key" in seen.everything)
        assertEquals(200, turn("claude-alpha--alpha-1", everything, "ordinary-tag").statusCode())
        assertTrue("ordinary-tag" in alpha.turns[before + 1].everything)
    }

    @Test
    fun `without a key, or with one the server does not know, nothing is answered`() {
        assertEquals(401, turn("claude-alpha--alpha-1", null).statusCode())
        assertEquals(401, turn("claude-alpha--alpha-1", "not-a-key").statusCode())
        assertEquals(401, door("models", null, null).statusCode())
    }

    private fun toml(tmp: Path): String {
        val keys = mapOf("alpha" to "alpha-secret-key", "beta" to "beta-secret-key").mapValues { (name, key) ->
            tmp.resolve("$name.json").also { Files.writeString(it, """{"api_key":"$key"}""") }
        }
        return """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$listen"
            commands = ["alpha", "beta"]
            key_prefix = "team_"

            [door.selector_aliases]
            "zeta--" = "beta"

            [providers.alpha]
            dialect = "anthropic-passthrough"
            base_url = "${alpha.baseUrl}"
            forward_headers = ["x-team-tag"]
            auth = { kind = "api-key", file = "${keys.getValue("alpha")}" }
            [[providers.alpha.models]]
            id = "alpha-1"
            context_window = 200000

            [providers.beta]
            dialect = "openai-chat"
            base_url = "${beta.baseUrl}"
            auth = { kind = "api-key", file = "${keys.getValue("beta")}" }
            [[providers.beta.models]]
            id = "beta-1"
            context_window = 200000
        """.trimIndent() + "\n"
    }
}
