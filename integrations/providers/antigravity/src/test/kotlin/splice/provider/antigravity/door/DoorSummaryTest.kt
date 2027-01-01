package splice.provider.antigravity.door

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path

internal class DoorSummaryTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a stale callback cannot cancel a reserved summary`() = race(callback = true)

    @Test
    fun `a new user correction wins without publishing an interrupted summary as a success`() = race(callback = false)

    private fun race(callback: Boolean) = runBlocking {
        val opened = dir.resolve("opened")
        val command = """
            echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"test","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"EMBER"}}}}'
            echo '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":{"stopReason":"end_turn"}}'
        """.trimIndent()
        val script = DoorTestFixtures.agyScript("test", command, onNew = "echo opened >> '$opened'")
        val exe = DoorTestFixtures.writeScript(dir, script)
        val tools = DoorTestFixtures.singleTool("read")
        val first = DoorTestFixtures.toolRequest(tools, "Initial")
        val summary = "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.\n\n" +
            "Your task is to create a detailed summary of the conversation so far.\n\n" +
            "REMINDER: Do NOT call any tools. Respond with plain text only — a <summary> block. " +
            "Tool calls will be rejected and you will fail the task."
        fun next(text: String) = DoorTestFixtures.followUpWithTool(tools, "Initial", "EMBER", text)
        val later = if (callback) {
            DoorTestFixtures.toolFollowUp(tools, "Initial", listOf(Triple("old", "read", "{}")), listOf("old"))
        } else {
            next("Correction")
        }
        val model = "gem-4-neon"
        val turn = DoorTurnScope(sessionHint = "desktop", desktopInput = true)
        AntigravityDoorEngine(this, Dispatchers.IO, LogSink {}, agy = listOf(exe.toString())).use { engine ->
            val sink = RecordingSink()
            engine.serve(first, model, sink, turn.sessionHint, desktopInput = true)
            assertEquals(listOf("EMBER"), sink.text)
            val summarySink = RecordingSink()
            val result = engine.withTurn(next(summary), model, turn.copy(compaction = true)) { plan ->
                // Enter acquisition synchronously while the summary holds the reservation.
                val contender = async(start = CoroutineStart.UNDISPATCHED) {
                    engine.withTurn(later, model, turn) { error("second owner while reserved") }
                }
                assertFalse(contender.isCompleted)
                contender.cancelAndJoin()
                (plan as DoorAgyDispatch.Ready).run(summarySink)
            }
            assertEquals(1, Files.readAllLines(opened).size)
            if (callback) {
                assertEquals(listOf("EMBER"), summarySink.text)
            } else {
                assertTrue(result is DoorAgyTurnResult.Failed)
                assertTrue(summarySink.text.isEmpty())
            }
            engine.serve(next("Correction"), model, RecordingSink(), turn.sessionHint, desktopInput = true)
            assertEquals(2, Files.readAllLines(opened).size)
        }
    }
}
