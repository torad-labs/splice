// NEW: how long, and how many, answers a head keeps for the retries of compactions whose clients left. An answer read
// back from disk after a restart began its two hours again, and a head held one recording more than its limit.
package splice.head.compact

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.minutes

private const val SUMMARY = "the summary"

/** The rest of a summary too large for the sockets between a head and a client that stops reading: 8 MB. */
private const val CHUNKS = 128
private const val CHUNK_CHARS = 65_536

/** A client that takes this much of an answer and no more. */
private const val SMALL_BUFFER = 4_096

/** The name [CompactionHead]'s client asks for its one model by. */
private const val MODEL = "claude-scripted--model"

class RetryAnswerLimitsTest(@param:TempDir private val tmp: Path) {
    private val time = VirtualTime(autoAdvance = true)
    private val provider = ScriptedProvider(time)
    private val heads = CopyOnWriteArrayList<CompactionHead>()

    @BeforeEach
    fun listen() = runBlocking { provider.start() }

    @AfterEach
    fun stop() = runBlocking {
        provider.release()
        heads.forEach { it.stop() }
        time.close()
        provider.stop()
    }

    /** Every head here keeps its answers in one folder, dated on the test's clock. */
    private suspend fun head(name: String): CompactionHead {
        val recordings = FileCompactionRecordings(tmp.resolve("kept"), now = time.wall)
        return CompactionHead.start(provider, tmp.resolve(name), recordings, time).also { heads += it }
    }

    @Test
    fun `an answer read back after a restart is not replayed once its two hours are over`() = runBlocking {
        val compaction = CompactionHead.compaction("compacting-session")
        provider.script(
            reply {
                anthropicStart()
                anthropicText(SUMMARY)
                hold()
                repeat(CHUNKS) { anthropicText("x".repeat(CHUNK_CHARS)) }
                anthropicEnd()
            },
            reply { anthropicAnswer("summarized again") },
        )
        val first = head("first")
        first.leaveMidway(compaction, SUMMARY)
        provider.release()
        first.awaitLog("detached compaction finished")

        // The next daemon reads the answer back at 1:59 for a retry whose client leaves before it is delivered.
        val next = head("next")
        time.advanceBy(119.minutes)
        leaveAtFirstBytes(next, compaction)
        assertEquals(1, provider.requests.size, "the retry was answered from the kept summary")
        assertEquals(1, next.held, "and the summary, not delivered, is still held")

        time.advanceBy(2.minutes)
        val late = next.client.send(compaction)

        assertEquals(2, provider.requests.size, "a retry two hours and a minute later is a new compaction")
        assertEquals("summarized again", late.text)
    }

    @Test
    fun `a head never holds more recordings than its limit`() = runBlocking {
        provider.script(reply { anthropicStart(); anthropicText(SUMMARY); hold(); anthropicEnd() })
        val head = head("busy")

        val running = (0..DEFAULT_CAPACITY).map { head.client.open(CompactionHead.compaction("session-$it")) }
        running.forEach { assertEquals(SUMMARY, it.awaitText(SUMMARY).text) }

        assertEquals(DEFAULT_CAPACITY, head.held)
    }

    /** Sends [compaction] as the head's own client does, takes the first bytes of its answer, and hangs up. */
    private suspend fun leaveAtFirstBytes(head: CompactionHead, compaction: ClientRequest) {
        withContext(Dispatchers.IO) {
            Socket().use { socket ->
                socket.receiveBufferSize = SMALL_BUFFER
                socket.connect(InetSocketAddress("127.0.0.1", head.port))
                val body = body(compaction).toByteArray()
                val request = "POST /v1/messages HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${head.port}\r\n" +
                    "Authorization: Bearer ${compaction.bearer}\r\n" +
                    "Content-Type: application/json\r\n" +
                    "x-claude-code-session-id: ${compaction.session}\r\n" +
                    "Content-Length: ${body.size}\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray() + body)
                socket.getOutputStream().flush()
                val began = socket.getInputStream().bufferedReader().readLine()
                assertTrue("200" in began, began)
            }
        }
    }

    /** The body `ClientReader` sends for [request], field for field: a retry is the same request. */
    private fun body(request: ClientRequest): String = buildJsonObject {
        put("model", MODEL)
        put("max_tokens", request.maxTokens)
        put("stream", request.stream)
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                put("content", request.text)
            }
        }
        request.extra.forEach { (name, value) -> put(name, value) }
    }.toString()
}
