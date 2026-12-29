// The agy a door turn starts, seen from agy's own side: it reports over HTTP which process it is and what it is
// answered.
package splice.provider.antigravity.door

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.provider.antigravity.AgentStarted
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class DoorAgyChildTest {
    @TempDir
    lateinit var tempDir: Path

    private val reports = LinkedBlockingQueue<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/report") { exchange ->
            reports += exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            exchange.sendResponseHeaders(HTTP_NO_CONTENT, -1)
            exchange.close()
        }
        start()
    }

    @AfterEach
    fun stopListening() = server.stop(0)

    @Test
    fun `an agy that cannot be taken in hand is ended`() {
        var child: Process? = null
        val refuses = AgentStarted { agent ->
            child = agent
            reported()
            error("no group for this agent")
        }
        try {
            val failure = runCatching { serve(refuses) }.exceptionOrNull()
            assertEquals("no group for this agent", failure?.message)
            assertTrue(checkNotNull(child).waitFor(WAIT_MS, TimeUnit.MILLISECONDS), "agy outlived its failed start")
        } finally {
            child?.destroyForcibly()
        }
    }

    @Test
    fun `the agy of a compaction or a title is handed over as a chat's is`() {
        val handed = mutableListOf<String>()
        val started = AgentStarted { handed += it.pid().toString() }
        val ran = listOf(false to false, true to false, false to true).map { (compaction, auxiliary) ->
            serve(started, compaction, auxiliary)
            reported().also { reported() }
        }
        assertEquals(ran, handed)
    }

    @Test
    fun `a request of agy's the chat does not serve is refused as an unknown method`() {
        serve(AgentStarted {})
        reported()
        val answer = Json.parseToJsonElement(reported()).jsonObject
        assertEquals(JsonPrimitive(REQUEST_ID), answer["id"])
        val error = answer.getValue("error").jsonObject
        assertEquals(JsonPrimitive(METHOD_NOT_FOUND), error["code"])
        assertTrue("fs/read_text_file" in error.getValue("message").jsonPrimitive.content)
    }

    /** One turn on an engine of its own, which hands each agy to [started]. */
    private fun serve(started: AgentStarted, compaction: Boolean = false, auxiliary: Boolean = false) = runBlocking {
        val agy = listOf(DoorTestFixtures.writeScript(tempDir, reportingAgy()).toString())
        val request = DoorTestFixtures.chatRequest("hello")
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = agy, started = started).use { engine ->
            val turn = withTimeout(WAIT_MS) {
                engine.serve(request, "gem-4-neon", RecordingSink(), compaction = compaction, auxiliary = auxiliary)
            }
            assertTrue(turn is DoorAgyTurnResult.Completed, "$turn")
        }
    }

    private fun reported(): String = checkNotNull(reports.poll(WAIT_MS, TimeUnit.MILLISECONDS)) { "agy did not report" }

    /** Reports its process, then in each prompt asks to read a file and reports the answer. */
    private fun reportingAgy(): String {
        val url = "http://127.0.0.1:${server.address.port}/report"
        return DoorTestFixtures.agyScript(
            session = "sess-report",
            onStart = """curl -sS --data "${'$'}${'$'}" "$url"""",
            onPrompt = """
                echo '{"jsonrpc":"2.0","id":$REQUEST_ID,"method":"fs/read_text_file","params":{}}'
                IFS= read -r answer
                curl -sS --data "${'$'}answer" "$url"
                echo "{\"jsonrpc\":\"2.0\",\"id\":${'$'}id,\"result\":{\"stopReason\":\"end_turn\"}}"
            """.trimIndent(),
        )
    }
}

private const val WAIT_MS = 10_000L
private const val HTTP_NO_CONTENT = 204
private const val REQUEST_ID = 7
private const val METHOD_NOT_FOUND = -32601
