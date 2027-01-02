// The gateway's directory of its owner's machines, on a real daemon with a keyed listener. Two of the owner's other
// machines each hold a device key. One says which sessions it runs and holds its connection to the gateway; the other
// reads who is reachable: the first machine's sessions with its device on each, alive while that machine holds its
// connection and not alive once it lets go. A device whose key is revoked has its connection ended and its sessions
// leave the directory.
package splice.app.server

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpResponse
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val REVIEW_ID = "3f2a9c1e-7b64-4d08-a5e3-9c1d2b7f6a40"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayDevicesDaemonTest {
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var gateway: PeerGateway
    private lateinit var studio: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        gateway = PeerGateway(tmp)
        studio = gateway.device("studio")
    }

    @AfterAll
    fun tearDown() {
        if (::gateway.isInitialized) gateway.close()
    }

    private fun device(name: String): String = gateway.device(name)

    private fun publish(key: String, sessions: String): HttpResponse<String> =
        gateway.ask("PUT", "/gateway/peers/sessions", """{"peers":$sessions}""", key)

    /** The rows the studio reads for the sessions on [device]. */
    private fun rows(device: String): List<JsonObject> {
        val answer = gateway.ask("GET", "/gateway/peers", null, studio)
        assertEquals(200, answer.statusCode(), answer.body())
        return json.parseToJsonElement(answer.body()).jsonObject.getValue("peers").jsonArray
            .map { it.jsonObject }.filter { it["device"]?.jsonPrimitive?.content == device }
    }

    private fun alive(device: String): List<Boolean> = rows(device).map { it.getValue("alive").jsonPrimitive.boolean }

    /** Waits for [done], which a machine letting go of its connection makes true within the gateway's next check. */
    private fun until(what: String, done: () -> Boolean) = runBlocking {
        withTimeoutOrNull(20.seconds) { while (!done()) delay(100.milliseconds) } ?: fail<Unit>("never: $what")
    }

    @Test
    fun `a device's sessions are listed with its device, alive while it holds its connection`() {
        val laptop = device("laptop")
        val published = publish(
            laptop,
            """[{"name":"dock review","sessionId":"$REVIEW_ID","alive":true,"source":"session","pid":41},
               {"name":"bridge","seat":"bridge","alive":true,"transport":"bg"}]""",
        )
        assertEquals(200, published.statusCode(), published.body())
        assertEquals(2, json.parseToJsonElement(published.body()).jsonObject.getValue("peers").jsonPrimitive.int)

        val listed = rows("laptop")
        assertEquals(listOf("dock review", "bridge"), listed.map { it.getValue("name").jsonPrimitive.content })
        assertEquals(REVIEW_ID, listed.first().getValue("sessionId").jsonPrimitive.content)
        assertNull(listed.first()["pid"], "only what another machine addresses a session by is passed on")
        assertEquals(listOf(false, false), alive("laptop"), "a machine that holds no connection is away")

        HeldPeerStream(gateway.port, laptop).use { held ->
            assertEquals(200, held.status)
            assertEquals("ready", held.event()?.first)
            assertEquals(listOf(true, true), alive("laptop"))
        }
        until("the laptop's sessions are not alive once it let go") { alive("laptop") == listOf(false, false) }
    }

    @Test
    fun `what a device publishes takes the place of what it published before`() {
        val tablet = device("tablet")
        publish(tablet, """[{"name":"first","alive":true},{"name":"second","alive":true}]""")
        publish(tablet, """[{"name":"second","alive":true}]""")
        assertEquals(listOf("second"), rows("tablet").map { it.getValue("name").jsonPrimitive.content })

        val refused = publish(tablet, """{"not":"a list"}""")
        assertEquals(400, refused.statusCode(), refused.body())
        assertTrue("peers" in refused.body(), refused.body())
        assertEquals(listOf("second"), rows("tablet").map { it.getValue("name").jsonPrimitive.content })
    }

    @Test
    fun `a device opening a second connection ends its first, and stays here`() {
        val desk = device("desk")
        publish(desk, """[{"name":"ledger","alive":true}]""")
        HeldPeerStream(gateway.port, desk).use { first ->
            assertEquals("ready", first.event()?.first)
            HeldPeerStream(gateway.port, desk).use { second ->
                assertEquals("ready", second.event()?.first)
                assertNull(first.event(), "the gateway ends the connection the device held before")
                assertEquals(listOf(true), alive("desk"))
            }
        }
    }

    @Test
    fun `a device whose key is revoked loses its connection and leaves the directory`() {
        val phone = device("phone")
        publish(phone, """[{"name":"notes","alive":true}]""")
        HeldPeerStream(gateway.port, phone).use { held ->
            assertEquals("ready", held.event()?.first)
            assertEquals(listOf(true), alive("phone"))

            gateway.revoke(phone)

            assertEquals(emptyList<JsonObject>(), rows("phone"), "a revoked device's sessions are listed to no one")
            assertNull(held.event(), "the gateway ends a revoked device's connection")
        }
        assertEquals(401, publish(phone, "[]").statusCode())
    }
}
