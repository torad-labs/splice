// NEW: a follower of a session's live reply gets the whole snapshot it joins on, however many blocks the turns in
// flight hold, over the route and socket the console reads it through.
package splice.head.live

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.memory.HeapBudget

/** Two replies of this many blocks, with the `turn` event each opens with, are two events more than a follower may
 *  fall behind. */
private const val BLOCKS = FOLLOWER_QUEUE_EVENTS / 2

class LiveSnapshotLengthTest {
    private val hub = LiveReplies(HeapBudget(heapLimitBytes = Long.MAX_VALUE, budgetBytes = Long.MAX_VALUE / 4))

    private fun frame(type: String, fields: String) = "event: $type\ndata: {\"type\":\"$type\",$fields}\n\n"

    private fun openReply(): LiveReply {
        val reply = hub.begin(
            LiveTurnFacts("s1", agent = null, model = "claude-x--model", head = "x", compact = false, suggestion = false),
        )
        reply.frame(frame("message_start", """"message":{"id":"msg","content":[]}"""))
        repeat(BLOCKS) { index ->
            reply.frame(frame("content_block_start", """"index":$index,"content_block":{"type":"text","text":""}"""))
            reply.frame(frame("content_block_delta", """"index":$index,"delta":{"type":"text_delta","text":"w"}"""))
        }
        return reply
    }

    private fun end(reply: LiveReply) {
        reply.frame(frame("message_delta", """"delta":{"stop_reason":"end_turn"}"""))
        reply.frame("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
    }

    /** The next event's name and the turn it is of; null once the response ends. */
    private suspend fun ByteReadChannel.event(): Pair<String, String>? {
        var name = ""
        while (true) {
            val line = readLine() ?: return null
            if (line.startsWith("event: ")) name = line.removePrefix("event: ")
            if (line.startsWith("data: ")) {
                val data = Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
                return name to data["turn"].toString().trim('"')
            }
        }
    }

    @Test
    fun `a follower that joins on more blocks than it may fall behind still gets every one`(): Unit = runBlocking {
        val replies = listOf(openReply(), openReply())
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            routing { get("/live") { LiveRoute { hub }.follow(call, "s1") } }
        }
        server.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            HttpClient(CIO).use { client ->
                client.prepareGet("http://127.0.0.1:$port/live").execute { response ->
                    val body = response.bodyAsChannel()
                    assertEquals("hello", body.event()?.first)
                    val events = ArrayList<Pair<String, String>>()
                    repeat(FOLLOWER_QUEUE_EVENTS) { body.event()?.let(events::add) }
                    replies.forEach(::end)
                    while (events.count { it.first == "end" } < replies.size) events += body.event() ?: break
                    val got = events.groupingBy { it }.eachCount()
                    val whole = replies.flatMap { reply ->
                        listOf("turn" to 1, "text" to BLOCKS, "end" to 1).map { (it.first to reply.id) to it.second }
                    }
                    assertEquals(whole.toMap(), got, "every block both replies had written, and then their ends")
                }
            }
        } finally {
            server.stop(0, 0)
        }
    }
}
