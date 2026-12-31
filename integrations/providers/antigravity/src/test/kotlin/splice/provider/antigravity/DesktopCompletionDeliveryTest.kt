package splice.provider.antigravity

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
        val seen = rig.run(ScriptedAgy(turns = listOf(first, "$receipt\n$finish"))) {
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
        val seen = rig.run(ScriptedAgy(turns = listOf(first, second))) {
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
