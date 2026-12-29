package splice.sessions.command.peer

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.sessions.peercontrol.SeatdExecResult

class CurrentWorkTest {
    private val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
    private val call =
        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"current_work","arguments":{}}}"""
    private var code = 0
    private var reply = """
        {"ok":true,"command":"fleet","result":{
          "id":"private-task","seatId":"private-seat","attempt":1,"updatedAt":42,"revision":7,"failedCount":0,
          "goal":"Benchmark the client","criteria":"Packaged run","state":"assigned",
          "pendingCount":0,"budgetExhausted":false}}
    """.trimIndent()

    private fun session(enabled: Boolean = true, bound: Boolean = true): PeerMcpStdio = PeerMcpStdio(
        env = EnvReader {
            when (it) {
                "SPLICE_CURRENT_WORK" -> if (enabled) "1" else null
                "SEATD_SEAT_TOKEN" -> if (bound) "synthetic" else null
                else -> null
            }
        },
        seatd = { _, _ -> SeatdExecResult(code, reply, "private-diagnostics") },
        errors = TerminalOutput {},
    )

    private suspend fun PeerMcpStdio.toolNames(): List<String> = Json.parseToJsonElement(answer(list)!!)
        .jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
        .map { it.jsonObject.getValue("name").jsonPrimitive.content }

    private suspend fun PeerMcpStdio.read(): JsonObject {
        val response = answer(call)!!
        assertFalse("private-" in response)
        val parts = Json.parseToJsonElement(response).jsonObject.getValue("result")
            .jsonObject.getValue("content").jsonArray
        return Json.parseToJsonElement(parts.single().jsonObject.getValue("text").jsonPrimitive.content).jsonObject
    }

    /** Whether [response] is a JSON-RPC error or a tool result marked as one. */
    private fun refused(response: String): Boolean {
        val answer = Json.parseToJsonElement(response).jsonObject
        return "error" in answer || answer["result"]?.jsonObject?.get("isError") == JsonPrimitive(true)
    }

    @Test
    fun `assigned seats can recover their own criteria but never claim verification`() = runBlocking {
        val session = session()
        assertTrue("current_work" in session.toolNames())
        val view = session.read()
        assertEquals(JsonPrimitive("Benchmark the client"), view["objective"])
        assertEquals(JsonPrimitive("Packaged run"), view.getValue("unverified").jsonArray.single())
        assertTrue(view.getValue("verified").jsonArray.isEmpty())
        assertEquals(JsonPrimitive("Benchmark the client"), view.getValue("ready").jsonArray.single())
        reply = reply.replace("assigned", "blocked").replace("42", "43").replace(":7,", ":8,")
        val blocked = session.read()
        assertTrue(blocked.getValue("ready").jsonArray.isEmpty())
        assertEquals(1, blocked.getValue("blocked").jsonArray.size)
    }

    @Test
    fun `normal discovery is unchanged without opt in or an exact seat claim`() = runBlocking {
        val normal = session(enabled = false).toolNames()
        assertTrue("list_peers" in normal)
        assertFalse("current_work" in normal)
        assertEquals(normal, session(bound = false).toolNames())
        val rejected = listOf("{}", "not json", reply.replace("true", "false"), reply.replace("assigned", "verified"))
        for (invalid in rejected) {
            reply = invalid
            assertEquals(normal, session().toolNames())
        }
    }

    @Test
    fun `a caller cannot select another assignment and a replaced claim never crosses the connection`() = runBlocking {
        val initial = reply
        for (replacement in listOf(
            initial.replace("private-seat", "new-seat"),
            initial.replace("private-task", "another-task"),
            initial.replace("attempt\":1", "attempt\":2"),
            initial.replace("42", "41"),
            initial.replace(":7,", ":6,"),
            initial.replace("assigned", "blocked"),
            """{"ok":false,"reason":"private-failure"}""",
        )) {
            reply = initial
            val session = session()
            assertTrue("current_work" in session.toolNames())
            val refusal = session.answer(call.replace("\"arguments\":{}", "\"arguments\":{\"seat\":\"neighbor\"}"))!!
            assertFalse("Benchmark" in refusal)
            assertTrue(refused(refusal), refusal)
            reply = replacement
            assertFalse("Benchmark" in session.answer(call)!!)
            reply = initial
            assertFalse("current_work" in session.toolNames())
        }
    }

    @Test
    fun `temporary CLI failure never returns cached work and additive metadata stays private`() = runBlocking {
        val session = session()
        assertTrue("current_work" in session.toolNames())
        code = -1
        assertFalse("Benchmark" in session.answer(call)!!)
        code = 0
        reply = reply.replace("\"id\":", "\"hidden\":\"private-extension\",\"id\":")
        assertEquals(JsonPrimitive("Benchmark the client"), session.read()["objective"])
        reply = reply.replace("Benchmark", "Bad\\u202elabel")
        assertFalse("current_work" in session().toolNames())
    }

    @Test
    fun `socket outage preserves only the pin and a refusal ends it`() = runBlocking {
        val session = session()
        val snapshot = reply
        assertTrue("current_work" in session.toolNames())
        code = 4
        reply = """{"ok":false,"command":"fleet","error":"UNREACHABLE","reason":"private-socket"}"""
        assertEquals(JsonPrimitive("unavailable"), session.read()["status"])
        code = 0
        reply = snapshot
        assertEquals(JsonPrimitive("Benchmark the client"), session.read()["objective"])
        code = 4
        reply = """{"ok":false,"command":"fleet","error":"BACKEND_DENIED"}"""
        assertEquals(JsonPrimitive("unavailable"), session.read()["status"])
        code = 0
        reply = snapshot
        assertFalse("current_work" in session.toolNames())
    }

    @Test
    fun `budget and failed dependency changes have their own revision`() = runBlocking {
        val session = session()
        reply = reply.replace("assigned", "pending").replace("pendingCount\":0", "pendingCount\":2")
        assertTrue("current_work" in session.toolNames())
        assertEquals(JsonPrimitive(7), session.read()["revision"])
        reply = reply.replace("failedCount\":0", "failedCount\":1").replace(":7,", ":8,")
        val view = session.read()
        assertEquals(JsonPrimitive(8), view["revision"])
        assertTrue("Failed or cancelled prerequisites: 1" in view.toString())
        reply = reply.replace(":8,", ":9,").replace("false", "true")
        assertEquals(JsonPrimitive(9), session.read()["revision"])
    }

    @Test
    fun `pending and exhausted work is never advertised as ready`() = runBlocking {
        val initial = reply
        for (hold in listOf(
            initial.replace("false", "true"),
            initial.replace("assigned", "pending").replace("pendingCount\":0", "pendingCount\":2"),
        )) {
            reply = hold
            val session = session()
            assertTrue("current_work" in session.toolNames())
            val view = session.read()
            assertTrue(view.getValue("ready").jsonArray.isEmpty())
            assertEquals(1, view.getValue("blocked").jsonArray.size)
        }
    }
}
