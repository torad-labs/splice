// One gateway, decision 2 (a device key and a member key), on a real daemon with no head. The owner issues a key for
// another machine of their own on the gateway's machine: `splice server key create --person <owner> --device <name>`.
// That key is served every provider the gateway has, the ones `[server] commands` keeps from members included, because
// the machine that holds it is the owner's too. A member's key still reaches only what `[server] commands` names. One
// device has one live key, the listener never issues one, and revoking it closes the gateway to that machine.
package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.testing.TestPorts
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

/** The owner, who is also the listener's administrator. */
private const val OWNER = "ola@example.com"

/** A teammate with a member key. */
private const val MEMBER = "kim@example.com"

/** The model of the provider `[server] commands` names, and of the one it leaves out. */
private const val TEAM_MODEL = "claude-alpha--alpha-1"
private const val OWN_MODEL = "claude-beta--beta-1"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeviceKeyDaemonTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private val beta = FormatProvider(Format.CHAT, "beta-1", "beta-ok")
    private lateinit var daemon: ServerModeDaemon
    private lateinit var laptop: String
    private lateinit var member: String
    private lateinit var admin: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        daemon = ServerModeDaemon(tmp, toml(tmp), control, listen)
        runBlocking { daemon.start() }
        laptop = daemon.command("key", "create", "--person", OWNER, "--device", "laptop")
        member = daemon.command("key", "create", "--person", MEMBER)
        admin = daemon.command("key", "create", "--person", OWNER)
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

    private fun listener(path: String, body: String?, key: String): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun turn(selector: String, key: String): HttpResponse<String> {
        val body = """{"model":"$selector","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}"""
        return listener("/door/v1/messages", body, key)
    }

    private fun models(key: String): List<String> =
        json.parseToJsonElement(listener("/door/v1/models", null, key).body()).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }

    @Test
    fun `a device key is served the provider the server keeps from members, and lists its models`() {
        val own = turn(OWN_MODEL, laptop)
        assertEquals(200, own.statusCode(), own.body())
        assertTrue("beta-ok" in own.body(), own.body())
        val team = turn(TEAM_MODEL, laptop)
        assertEquals(200, team.statusCode(), team.body())
        assertTrue("alpha-ok" in team.body(), team.body())
        assertEquals(listOf(TEAM_MODEL, OWN_MODEL), models(laptop))
    }

    @Test
    fun `a member key is still served only what the server's commands name, and the other provider is sent nothing`() {
        val sent = beta.turns.size
        val refused = turn(OWN_MODEL, member)
        assertNotEquals(200, refused.statusCode(), refused.body())
        assertEquals(sent, beta.turns.size, "a provider kept from members is sent nothing for one")
        assertEquals(200, turn(TEAM_MODEL, member).statusCode())
        assertEquals(listOf(TEAM_MODEL), models(member))
    }

    @Test
    fun `the owner's own member key is no device key`() {
        val sent = beta.turns.size
        assertNotEquals(200, turn(OWN_MODEL, admin).statusCode())
        assertEquals(sent, beta.turns.size)
        assertEquals(listOf(TEAM_MODEL), models(admin))
    }

    @Test
    fun `concurrent requests for one device issue one key and name that key to the other caller`() {
        val attempts = runBlocking {
            List(2) {
                async(Dispatchers.IO) { daemon.attempt("key", "create", "--person", OWNER, "--device", "studio") }
            }.awaitAll()
        }
        val issued = attempts.single { it.exit == 0 }.said.lines().first()
        val conflict = attempts.single { it.exit != 0 }.said
        assertTrue(issued.substringBeforeLast('_') in conflict)
        assertEquals(200, turn(OWN_MODEL, issued).statusCode())
    }

    @Test
    fun `a device has one live key, and revoking it shuts that machine out and frees the name`() {
        val tablet = daemon.command("key", "create", "--person", OWNER, "--device", "tablet")
        assertEquals(200, turn(OWN_MODEL, tablet).statusCode())

        val again = daemon.attempt("key", "create", "--person", OWNER, "--device", "tablet")
        assertNotEquals(0, again.exit, again.said)
        val prefix = tablet.substringBeforeLast('_')
        assertTrue(prefix in again.said, "the refusal names the key that holds the device: ${again.said}")

        daemon.command("key", "revoke", prefix)
        assertEquals(401, turn(OWN_MODEL, tablet).statusCode())
        val reissued = daemon.command("key", "create", "--person", OWNER, "--device", "tablet")
        assertEquals(200, turn(OWN_MODEL, reissued).statusCode())
    }

    @Test
    fun `the listener issues no device key, even to its administrator`() {
        val asked = listener("/server/api/keys", """{"person":"$OWNER","device":"phone"}""", admin)
        assertEquals(400, asked.statusCode(), asked.body())
        assertTrue("--device" in asked.body(), "the refusal names the command that issues one: ${asked.body()}")
        val ordinary = listener("/server/api/keys", """{"person":"$MEMBER"}""", admin)
        assertEquals(201, ordinary.statusCode(), ordinary.body())
    }

    @Test
    fun `a device name that is no host label is refused`() {
        for (name in listOf("My Laptop", "-laptop", "l".repeat(64))) {
            val asked = daemon.attempt("key", "create", "--person", OWNER, "--device", name)
            assertNotEquals(0, asked.exit, "$name: ${asked.said}")
        }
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
            commands = ["alpha"]
            admins = ["$OWNER"]
            key_prefix = "team_"

            [providers.alpha]
            dialect = "anthropic-passthrough"
            base_url = "${alpha.baseUrl}"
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
