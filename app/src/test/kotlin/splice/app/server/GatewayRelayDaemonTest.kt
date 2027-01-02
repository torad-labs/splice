// A message between two of the owner's machines, relayed by the gateway, on a real daemon with a keyed listener. Each
// machine is a device key and what a device's daemon does with it: it says which sessions it runs, holds its
// connection, takes what arrives on it and answers how the delivery went. The sender is answered what the receiving
// machine said. A machine that is away is answered as unavailable, with nothing dispatched and nothing kept for it.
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
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayRelayDaemonTest {
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var gateway: PeerGateway
    private lateinit var laptop: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        gateway = PeerGateway(tmp)
        laptop = gateway.device("laptop")
    }

    @AfterAll
    fun tearDown() {
        if (::gateway.isInitialized) gateway.close()
    }

    private fun parsed(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    private fun text(row: JsonObject, field: String): String? = row[field]?.jsonPrimitive?.content

    /** A device that runs [session] and holds its connection: its key and that connection, opened and ready. */
    private fun here(device: String, session: String): Pair<String, HeldPeerStream> {
        val key = gateway.device(device)
        val published = gateway.ask("PUT", "/gateway/peers/sessions", """{"peers":[{"name":"$session"}]}""", key)
        assertEquals(200, published.statusCode(), published.body())
        val held = HeldPeerStream(gateway.port, key)
        assertEquals("ready", held.event()?.first)
        return key to held
    }

    /** The laptop's send of [body], answered once the device behind [held], whose key is [key], has taken the message
     *  off its connection and said it was accepted. The frame the device read, and what the laptop was answered. */
    private fun relayed(body: String, key: String, held: HeldPeerStream): Pair<JsonObject, HttpResponse<String>> =
        runBlocking {
            val sent = async(Dispatchers.IO) { gateway.ask("POST", "/gateway/peers/send", body, laptop) }
            val (event, data) = checkNotNull(held.event()) { "the gateway ended the connection" }
            assertEquals("message", event)
            val frame = parsed(data)
            accepted(frame, key)
            frame to sent.await()
        }

    /** The device whose key is [key] says the delivery [frame] brought was accepted by its session. */
    private fun accepted(frame: JsonObject, key: String) {
        val outcome = """{"delivery":"${text(frame, "delivery")}","status":202,""" +
            """"body":{"msgId":"m-1","status":"accepted","to":{"name":"ledger"}}}"""
        val taken = gateway.ask("POST", "/gateway/peers/stream", outcome, key)
        assertEquals(200, taken.statusCode(), taken.body())
    }

    @Test
    fun `a message to a session on another device goes down that device's connection, and its answer comes back`() {
        val (key, held) = here("studio", "ledger")
        held.use {
            val body = """{"from":"walk-a","device":"phone","to":"ledger@studio","text":"the build is green"}"""
            val (frame, answer) = relayed(body, key, held)

            assertEquals("laptop", text(frame, "device"), "the sender's device is the one its key names")
            val message = frame.getValue("message").jsonObject
            assertEquals("ledger", text(message, "to"), "the device reads the name of a session of its own")
            assertEquals("the build is green", text(message, "text"))
            assertEquals("walk-a", text(message, "from"))
            assertEquals(202, answer.statusCode(), answer.body())
            assertEquals("m-1", text(parsed(answer.body()), "msgId"))
        }
    }

    @Test
    fun `a plain name that one other device's session answers to is relayed there`() {
        val (key, held) = here("desk", "harbor")
        held.use {
            val (frame, answer) = relayed("""{"to":"harbor","text":"by name alone"}""", key, held)
            assertEquals("harbor", text(frame.getValue("message").jsonObject, "to"))
            assertEquals(202, answer.statusCode(), answer.body())
        }
    }

    @Test
    fun `a device that is away is answered as unavailable, and nothing waits for it`(): Unit = runBlocking {
        val tablet = gateway.device("tablet")
        gateway.ask("PUT", "/gateway/peers/sessions", """{"peers":[{"name":"notes"}]}""", tablet)

        val body = """{"to":"notes@tablet","text":"are you there"}"""
        val answer = gateway.ask("POST", "/gateway/peers/send", body, laptop)

        assertEquals(503, answer.statusCode(), answer.body())
        val said = parsed(answer.body())
        assertEquals("unavailable", text(said, "status"))
        assertTrue("tablet is away" in text(said, "reason").orEmpty(), answer.body())
        assertTrue("No message was dispatched" in text(said, "reason").orEmpty(), answer.body())

        HeldPeerStream(gateway.port, tablet).use { held ->
            assertEquals("ready", held.event()?.first)
            val later = async(Dispatchers.IO) {
                gateway.ask("POST", "/gateway/peers/send", """{"to":"notes@tablet","text":"and now"}""", laptop)
            }
            val frame = parsed(checkNotNull(held.event()) { "the gateway ended the connection" }.second)
            val text = text(frame.getValue("message").jsonObject, "text")
            assertEquals("and now", text, "the first message was not kept for the tablet's return")
            accepted(frame, tablet)
            assertEquals(202, later.await().statusCode())
        }
    }

    @Test
    fun `a machine that holds no device key is no machine to send to`() {
        val answer = gateway.ask("POST", "/gateway/peers/send", """{"to":"notes@nowhere","text":"hello"}""", laptop)
        assertEquals(404, answer.statusCode(), answer.body())
        assertTrue("nowhere" in answer.body(), answer.body())
    }

    @Test
    fun `a name two devices' sessions answer to is answered with each one's address`() {
        val (_, first) = here("north", "twin")
        val (_, second) = here("south", "twin")
        first.use {
            second.use {
                val answer = gateway.ask("POST", "/gateway/peers/send", """{"to":"twin","text":"which"}""", laptop)
                assertEquals(409, answer.statusCode(), answer.body())
                val choices = parsed(answer.body()).getValue("choices").jsonArray.map { it.jsonPrimitive.content }
                assertEquals(listOf("twin@north", "twin@south"), choices)
            }
        }
    }

    @Test
    fun `only the device a message went to may say how its delivery went`() {
        val (_, held) = here("attic", "ledger")
        held.use {
            runBlocking {
                val sent = async(Dispatchers.IO) {
                    gateway.ask("POST", "/gateway/peers/send", """{"to":"ledger@attic","text":"one"}""", laptop)
                }
                val frame = parsed(checkNotNull(held.event()).second)
                val outcome = """{"delivery":"${text(frame, "delivery")}","status":200,"body":{"msgId":"forged"}}"""
                assertEquals(404, gateway.ask("POST", "/gateway/peers/stream", outcome, laptop).statusCode())
                held.close()
                val answer = sent.await()
                assertEquals(502, answer.statusCode(), answer.body())
                assertTrue("may have arrived" in answer.body(), answer.body())
            }
        }
    }
}
