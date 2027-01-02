// Two real daemons: a gateway in server mode that issued a device key, and a machine that joined it. The joined
// machine's own gateway lists and runs the other's models under the names the other gives them, its own provider keeps a
// name both use, and a session's launch never holds the key or the other machine's address. A gateway that is off or
// that revoked the key is named, with why, as a session starts.
package splice.app.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.storage.config.FileHeldKey
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

private const val OWNER = "ola@example.com"

/** The selector both machines give a model of their own, and the one only the gateway has. */
private const val SHARED = "claude-alpha--alpha-1"
private const val FAR = "claude-beta--beta-1"

class JoinedServingDaemonTest {
    @TempDir
    lateinit var tmp: Path

    private val listen = TestPorts.reserve()
    private val gateway = "http://127.0.0.1:$listen"
    private val http = HttpClient.newHttpClient()
    private val farAlpha = FormatProvider(Format.MESSAGES, "alpha-1", "far-alpha-ok")
    private val farBeta = FormatProvider(Format.CHAT, "beta-1", "far-beta-ok")
    private val nearAlpha = FormatProvider(Format.MESSAGES, "alpha-1", "near-alpha-ok")
    private lateinit var far: ServerModeDaemon
    private lateinit var laptop: Laptop
    private lateinit var key: String

    @BeforeEach
    fun setUp() {
        far = far()
        runBlocking { far.start() }
        key = far.command("key", "create", "--person", OWNER, "--device", "laptop")
        val home = Files.createDirectories(tmp.resolve("laptop"))
        laptop = Laptop(home, provider("alpha", "anthropic-passthrough", nearAlpha, "alpha-1"))
        val joined = laptop.join(key, gateway, "--key-stdin", "--as", "desk")
        assertEquals(0, joined.exit, joined.said)
    }

    @AfterEach
    fun tearDown() {
        runBlocking { far.stop() }
        listOf(farAlpha, farBeta, nearAlpha).forEach(FormatProvider::stop)
        http.close()
    }

    @Test
    fun `a joined gateway's models are listed and run here by its names, beside this machine's own`() = near {
        assertEquals(listOf(SHARED, "$SHARED@desk", FAR), models())
        val said = mapOf(SHARED to "near-alpha-ok", "$SHARED@desk" to "far-alpha-ok", FAR to "far-beta-ok")
        said.forEach { (selector, words) ->
            val answer = turn(selector)
            assertEquals(200, answer.statusCode(), "$selector: ${answer.body()}")
            assertTrue(words in answer.body(), "$selector: ${answer.body()}")
        }
        assertEquals(1, nearAlpha.turns.size)
        assertFalse(farBeta.turns.any { key in it.everything }, "the device key stops at the gateway")
    }

    @Test
    fun `a launch holds neither the key nor the gateway's address, and is quiet while the gateway answers`() = near {
        val recipe = launch()
        assertFalse(key in recipe || gateway in recipe || "gateway desk" in recipe, recipe)
    }

    @Test
    fun `a gateway that is off is named as a session starts, and its models run once it is back`() {
        runBlocking { far.stop() }
        near {
            assertEquals(listOf(SHARED), models())
            val recipe = launch()
            assertTrue(Regex("gateway desk +$gateway can't be reached") in recipe, recipe)
            assertEquals(200, turn(SHARED).statusCode(), "this machine's own model still runs")
            far = far()
            runBlocking { far.start() }
            val answer = turn(FAR)
            assertEquals(200, answer.statusCode(), answer.body())
            assertTrue("far-beta-ok" in answer.body(), answer.body())
            assertEquals(listOf(SHARED, "$SHARED@desk", FAR), models())
        }
    }

    @Test
    fun `a revoked key is named as a session starts, and its turns are refused`() = near {
        far.command("key", "revoke", key.substringBeforeLast('_'))
        val recipe = launch()
        assertTrue(Regex("gateway desk +$gateway refused: [^\"]*revoked") in recipe, recipe)
        val refused = turn(FAR)
        assertEquals(403, refused.statusCode(), refused.body())
        assertTrue("splice join $gateway --key-stdin" in refused.body(), refused.body())
        assertFalse(key in refused.body())
    }

    private fun far(): ServerModeDaemon {
        val dir = Files.createDirectories(tmp.resolve("far"))
        val control = TestPorts.reserve()
        val toml = """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$listen"
            commands = ["alpha"]
            admins = ["$OWNER"]
        """.trimIndent()
        val providers = provider("alpha", "anthropic-passthrough", farAlpha, "alpha-1") + "\n" +
            provider("beta", "openai-chat", farBeta, "beta-1")
        return ServerModeDaemon(dir, "$toml\n\n$providers\n", control, listen)
    }

    private fun provider(name: String, dialect: String, at: FormatProvider, model: String): String {
        val secret = Files.writeString(tmp.resolve("$name.json"), """{"api_key":"$name-secret-key"}""")
        return """
            [providers.$name]
            dialect = "$dialect"
            base_url = "${at.baseUrl}"
            auth = { kind = "api-key", file = "$secret" }
            [[providers.$name.models]]
            id = "$model"
            context_window = 200000
        """.trimIndent()
    }

    /** Runs [checks] while the joined machine's daemon is up, in a home of its own. */
    private fun near(checks: () -> Unit) {
        val home = Files.createDirectories(tmp.resolve("home"))
        UserHome.within(home) {
            DesktopFixtures.within(tmp.resolve("etc/managed-settings.json")) {
                val daemon = Daemon(
                    TopologyLoader.parse(laptop.config.readText()),
                    statePaths = StatePaths(baseOverride = laptop.state),
                    log = {},
                    topologyPath = laptop.config,
                )
                try {
                    runBlocking {
                        daemon.start()
                        awaitListening(laptop.control)
                    }
                    checks()
                } finally {
                    runBlocking { daemon.stop() }
                }
            }
        }
    }

    private fun terminal(): String = StatePaths(baseOverride = laptop.state).terminalKeyFile
        .let { FileHeldKey(it, "splice-terminal-", "claude", "", {}).get() }

    private fun models(): List<String> {
        val listed = ask("/door/v1/models", null, terminal())
        return Json.parseToJsonElement(listed.body()).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    private fun turn(selector: String): HttpResponse<String> = ask(
        "/door/v1/messages",
        """{"model":"$selector","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}""",
        terminal(),
    )

    private fun launch(): String {
        val mgmt = MgmtKey(StatePaths(baseOverride = laptop.state)).get()
        val answer = ask("/launch/claude-splice", """{"args":[]}""", mgmt)
        assertEquals(200, answer.statusCode(), answer.body())
        return answer.body()
    }

    private fun ask(path: String, body: String?, bearer: String): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${laptop.control}$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $bearer")
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
