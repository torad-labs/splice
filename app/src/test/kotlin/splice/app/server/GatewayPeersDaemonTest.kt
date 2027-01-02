// Peers through the gateway, on a real daemon with a keyed listener and one Claude Code session on its machine. The
// owner's other machine holds a device key, issued with `splice server key create --person <owner> --device laptop`.
// With it that machine reads the sessions it may address, each with the device it runs on, and sends one of them a
// message, which the session is shown as from the device on the key and never from a device the body names. A member's
// key opens none of it, a request with no live key is a 401, and neither reaches the session.
package splice.app.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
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

private const val OWNER = "ola@example.com"
private const val MEMBER = "kim@example.com"

/** The session on the gateway's machine, as its registry names it. */
private const val SESSION_NAME = "harbor-notes"
private const val SESSION_ID = "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayPeersDaemonTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private lateinit var daemon: ServerModeDaemon
    private lateinit var session: PeerMachineSession
    private lateinit var laptop: String
    private lateinit var member: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        session = PeerMachineSession(home, SESSION_NAME, SESSION_ID, tmp.resolve("run"))
        daemon = ServerModeDaemon(tmp, toml(tmp), control, listen, home = home)
        runBlocking { daemon.start() }
        laptop = daemon.command("key", "create", "--person", OWNER, "--device", "laptop")
        member = daemon.command("key", "create", "--person", MEMBER)
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::daemon.isInitialized) runBlocking { daemon.stop() }
        } finally {
            if (::session.isInitialized) session.close()
            alpha.stop()
            http.close()
        }
    }

    private fun ask(path: String, body: String?, key: String?): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Content-Type", "application/json")
        key?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun listed(key: String): JsonObject {
        val answer = ask("/gateway/peers", null, key)
        assertEquals(200, answer.statusCode(), answer.body())
        return json.parseToJsonElement(answer.body()).jsonObject
    }

    private fun text(row: JsonObject, field: String): String? = row[field]?.jsonPrimitive?.content

    /** What the session reads when [body] is posted with the laptop's key, and what the sender was answered. */
    private fun delivered(body: String): Pair<HttpResponse<String>, String> = runBlocking {
        val arrival = async(Dispatchers.IO) { session.arrival() }
        val answer = ask("/gateway/peers/send", body, laptop)
        assertTrue(answer.statusCode() in 200..299, "${answer.statusCode()} ${answer.body()}")
        answer to arrival.await()
    }

    @Test
    fun `a device key lists the gateway machine's sessions, each with the device it runs on`() {
        val answer = listed(laptop)
        val gateway = text(answer, "gateway")
        assertEquals("laptop", text(answer, "device"), "the caller is told the name its key carries")
        val row = answer.getValue("peers").jsonArray.map { it.jsonObject }.single { text(it, "name") == SESSION_NAME }
        assertEquals(SESSION_ID, text(row, "sessionId"))
        assertEquals(gateway, text(row, "device"))
        assertEquals(setOf("name", "sessionId", "alive", "transport", "source", "device"), row.keys)
    }

    @Test
    fun `a message sent with a device key reaches the session as from that device`() {
        val (answer, arrival) = delivered("""{"to":"$SESSION_ID","text":"the build is green"}""")
        assertTrue("the build is green" in arrival, arrival)
        assertTrue("shell@laptop" in arrival, "the sender's machine is the one the key names: $arrival")
        val to = json.parseToJsonElement(answer.body()).jsonObject.getValue("to").jsonObject
        assertEquals(SESSION_ID, text(to, "sessionId"))
    }

    @Test
    fun `a session is reached at the gateway's own name, and a body cannot name the sender's device`() {
        val gateway = text(listed(laptop), "gateway")
        val body = """{"from":"walk-a","device":"studio","to":"$SESSION_ID@$gateway","text":"second message"}"""
        val (_, arrival) = delivered(body)
        assertTrue("second message" in arrival, arrival)
        assertTrue("walk-a" in arrival, arrival)
        assertTrue("studio" !in arrival, "a device the body claims is never shown: $arrival")
    }

    @Test
    fun `a member key is refused the peer routes and told which key opens them`() {
        for ((path, body) in listOf("/gateway/peers" to null, "/gateway/peers/send" to SEND_TO_SESSION)) {
            val refused = ask(path, body, member)
            assertEquals(403, refused.statusCode(), "$path: ${refused.body()}")
            assertTrue("--device" in refused.body(), refused.body())
            assertTrue(SESSION_NAME !in refused.body(), "a member is told of no session: ${refused.body()}")
        }
    }

    @Test
    fun `a request with no live key is a 401, whichever peer route it asks`() {
        val tablet = daemon.command("key", "create", "--person", OWNER, "--device", "tablet")
        assertEquals(200, ask("/gateway/peers", null, tablet).statusCode())
        daemon.command("key", "revoke", tablet.substringBeforeLast('_'))

        for (key in listOf(null, "team_unknown_0000000000000000", tablet)) {
            assertEquals(401, ask("/gateway/peers", null, key).statusCode())
            assertEquals(401, ask("/gateway/peers/send", SEND_TO_SESSION, key).statusCode())
        }
    }

    @Test
    fun `a device key is told when it asks for no peer route`() {
        val answer = ask("/gateway/peers/nothing", null, laptop)
        assertEquals(404, answer.statusCode(), answer.body())
        assertTrue("peer routes" in answer.body(), answer.body())
    }

    private fun toml(tmp: Path): String {
        val key = tmp.resolve("alpha.json").also { Files.writeString(it, """{"api_key":"alpha-secret-key"}""") }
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
            auth = { kind = "api-key", file = "$key" }
            [[providers.alpha.models]]
            id = "alpha-1"
            context_window = 200000
        """.trimIndent() + "\n"
    }
}

private const val SEND_TO_SESSION = """{"to":"$SESSION_ID","text":"not for a member"}"""
