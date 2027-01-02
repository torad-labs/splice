// v0.4.0 FEATURES.md §7 on the anthropic passthrough wire, through the REAL HeadServer and a real HTTP upstream: a
// compaction carries the operator's text as one block after the client's own last user message, with everything the
// client sent before it untouched, and an ordinary turn goes upstream as the client sent it.
package splice.head

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.compaction.CompactionConfig
import splice.head.compact.CompactionTail
import splice.storage.compaction.CompactionInstructions
import splice.upstream.transport.UpstreamClient
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private const val OPERATOR_TEXT = "KEEP EVERY OPEN CONSTRAINT VERBATIM"
private const val SUMMARIZER = "You are tasked with summarizing conversations for another agent."

// What the client sent before its last message, that message as it sent it, and as a compaction carries it.
private const val EARLIER = """{"role":"user","content":[{"type":"text","text":"first"}]},""" +
    """{"role":"assistant","content":[{"type":"text","text":"reply"}]}"""
private const val LAST_BLOCK = """{"type":"text","text":"carry on"}"""
private const val CLIENT_MESSAGES = """[$EARLIER,{"role":"user","content":[$LAST_BLOCK]}]"""
private const val COMPACTION_MESSAGES =
    """[$EARLIER,{"role":"user","content":[$LAST_BLOCK,{"type":"text","text":"$OPERATOR_TEXT"}]}]"""

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeadServerPassthroughCompactionTailTest {

    private val received = CopyOnWriteArrayList<String>()
    private val upstream: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    private lateinit var head: HeadServer

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        upstream.answerMessages(received, messagesStream())
        upstream.start()
        val provider = fableProvider(fableCatalog(), HeldKeyAuth(), "http://127.0.0.1:${upstream.address.port}")
        val tail = CompactionTail(CompactionInstructions(CompactionConfig(instructions = OPERATOR_TEXT), tmp))
        head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                seams = HeadDeps.HeadSeams(session = HeadDeps.SessionSeams(compactionTail = tail)),
            ),
        )
        runBlocking { head.start() }
    }

    @AfterAll
    fun tearDown() {
        runBlocking { head.stop() }
        upstream.stop(0)
        client.close()
    }

    private suspend fun send(system: String): String {
        val before = received.size
        val reply = client.post("http://127.0.0.1:${head.port}/v1/messages") {
            header("Content-Type", "application/json")
            header("x-claude-code-session-id", "sess-passthrough")
            setBody(
                """{"model":"claude-splice--claude-fable-5","stream":true,"max_tokens":64,"system":"$system",""" +
                    """"messages":$CLIENT_MESSAGES}""",
            )
        }.bodyAsText()
        assertTrue(reply.contains("message_stop"), "the turn completed: $reply")
        return received.drop(before).single()
    }

    private fun messagesOf(wire: String) = Json.parseToJsonElement(wire).jsonObject.getValue("messages")

    @Test
    fun `a compaction carries the text after the last user message, an ordinary turn goes untouched`() = runBlocking {
        val compaction = send(SUMMARIZER)
        val ordinary = send("You are a test.")

        assertEquals(Json.parseToJsonElement(COMPACTION_MESSAGES), messagesOf(compaction))
        assertEquals(Json.parseToJsonElement(CLIENT_MESSAGES), messagesOf(ordinary))
        assertFalse(ordinary.contains(OPERATOR_TEXT), "an ordinary turn never carries it")
    }
}
