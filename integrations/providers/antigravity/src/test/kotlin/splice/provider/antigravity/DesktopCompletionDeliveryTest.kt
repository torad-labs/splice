package splice.provider.antigravity

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.provider.antigravity.JsonFields.obj
import splice.provider.antigravity.JsonFields.str
import java.nio.file.Path

internal class DesktopCompletionDeliveryTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `replayed idle child receipt cannot reopen the pane or repeat its result during the next prompt`() {
        val receipt = update("a", "completed", "audit finished")
        val first = listOf(start("a"), finish, receipt).joinToString("\n")
        val rig = AgyRig(tmp)
        val seen = DesktopProcess.run(rig, ScriptedAgy(turns = listOf(first, "$receipt\n$finish"))) {
            send(user(1))
            result()
            next { it.str("subtype") == "task_notification" }
            send(user(2))
            result()
        }.lines

        val notices = seen.filter { it.str("subtype") == "task_notification" }
        assertEquals(listOf("audit finished"), notices.map { it.str("summary") })
        assertEquals(1, seen.count { it.str("subtype") == "task_started" })
        assertEquals(1, seen.count { it.str("type") == "user" && "tool_result" in it.toString() })
        assertEquals(2, rig.asked("session/prompt").size)
    }

    @Test
    fun `idle progress and foreign terminal stay quiet while siblings finish and an explicit new call reuses an id`() {
        // show_widget returns a text fallback. Rendering itself belongs to the MCP Apps client.
        val fallback = "\"Chart\" is drawn inline in the conversation by clients that draw MCP Apps. Any other " +
            "client shows only this answer, so your reply should say in words what the visual shows."
        val first = listOf(
            start("a"),
            start("b"),
            finish,
            update("a", "in_progress", "quiet FYI"),
            """say '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"other","update":""" +
                """{"sessionUpdate":"tool_call_update","toolCallId":"a","status":"failed","rawOutput":"foreign"}}}'""",
            update("b", "completed", fallback),
            update("a", "completed", "audit finished"),
        ).joinToString("\n")
        val second = listOf(start("a"), update("a", "completed", "new audit"), finish).joinToString("\n")
        val rig = AgyRig(tmp)
        val seen = DesktopProcess.run(rig, ScriptedAgy(turns = listOf(first, second))) {
            send(user(1))
            result()
            next { it.str("subtype") == "task_notification" && it.str("task_id") == "a" }
            send(user(2))
            result()
        }.lines

        val notices = seen.filter { it.str("subtype") == "task_notification" }
        assertEquals(listOf("b", "a", "a"), notices.map { it.str("task_id") })
        assertEquals(listOf(fallback, "audit finished", "new audit"), notices.map { it.str("summary") })
        assertEquals(setOf("s-1"), notices.map { it.str("session_id") }.toSet())
        assertEquals(setOf("completed"), notices.map { it.str("status") }.toSet())
        assertFalse(seen.any { "quiet FYI" in it.toString() || "foreign" in it.toString() })
        assertEquals(2, rig.asked("session/prompt").size)
    }

    @Test
    fun `unknown terminal child update cannot open a pane or consume the next explicit start`() {
        // A replay after receipt eviction has no matching call in this session.
        val turn = listOf(
            update("a", "completed", "stale audit"),
            """upd '{"sessionUpdate":"tool_call_update","toolCallId":"read","kind":"read","status":"in_progress"}'""",
            """upd '{"sessionUpdate":"tool_call_update","toolCallId":"read","status":"completed",""" +
                """"rawOutput":"file ok"}'""",
            start("a"),
            update("a", "completed", "fresh audit"),
            finish,
        ).joinToString("\n")
        val seen = DesktopProcess.run(AgyRig(tmp), ScriptedAgy(turns = listOf(turn))) {
            send(user(1))
            result()
        }.lines

        val starts = seen.filter { it.str("subtype") == "task_started" }
        assertEquals(listOf("a"), starts.map { it.str("task_id") })
        assertEquals("Auditor", starts.single().str("description"))
        val notices = seen.filter { it.str("subtype") == "task_notification" }
        assertEquals(listOf("fresh audit"), notices.map { it.str("summary") })
        val results = seen.filter { it.str("type") == "user" }.flatMap {
            (it.obj("message")["content"] as? JsonArray).orEmpty()
        }.map { it.jsonObject }.filter { it.str("type") == "tool_result" }
        assertEquals(listOf("read", "a"), results.map { it.str("tool_use_id") })
        assertEquals(listOf("file ok", "fresh audit"), results.map { it.str("content") })
    }

    private val finish = "stop \"\$id\" end_turn"

    private fun user(turn: Int) =
        """{"type":"user","uuid":"u-$turn","message":{"role":"user","content":"audit $turn"}}"""

    private fun start(id: String) =
        """upd '{"sessionUpdate":"tool_call","toolCallId":"$id","name":"invoke_subagent","status":"in_progress",""" +
            """"rawInput":{"Prompt":"Audit $id","Role":"Auditor","TypeName":"research"}}'"""

    private fun update(id: String, status: String, text: String) =
        """upd '{"sessionUpdate":"tool_call_update","toolCallId":"$id","name":"invoke_subagent",""" +
            """"status":"$status","rawOutput":${JsonPrimitive(text)}}'"""
}
