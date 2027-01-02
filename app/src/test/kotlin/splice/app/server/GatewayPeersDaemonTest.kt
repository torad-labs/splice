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
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

/** The session on the gateway's machine, as its registry names it. */
private const val SESSION_NAME = "harbor-notes"
private const val SESSION_ID = "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayPeersDaemonTest {
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var gateway: PeerGateway
    private lateinit var session: PeerMachineSession
    private lateinit var laptop: String
    private lateinit var member: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        session = PeerMachineSession(home, SESSION_NAME, SESSION_ID, tmp.resolve("run"))
        gateway = PeerGateway(tmp, home)
        laptop = gateway.device("laptop")
        member = gateway.member()
        // The first request waits out the start of the daemon's peer routes, which is no part of a delivery's time.
        assertEquals(200, gateway.ask("GET", "/gateway/peers", null, laptop).statusCode())
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::gateway.isInitialized) gateway.close()
        } finally {
            if (::session.isInitialized) session.close()
        }
    }

    private fun ask(path: String, body: String?, key: String?): HttpResponse<String> =
        gateway.ask(if (body == null) "GET" else "POST", path, body, key)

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
        val tablet = gateway.device("tablet")
        assertEquals(200, ask("/gateway/peers", null, tablet).statusCode())
        gateway.revoke(tablet)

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
}

private const val SEND_TO_SESSION = """{"to":"$SESSION_ID","text":"not for a member"}"""
