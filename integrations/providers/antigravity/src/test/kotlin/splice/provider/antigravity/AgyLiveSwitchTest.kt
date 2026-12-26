// A session agy already knows, taken up again after a switch: what agy is told of the turns since its last one, and
// how a turn still running ends when Desktop switches to Claude.
package splice.provider.antigravity

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class AgyLiveSwitchTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `back on Gemini after Claude, agy is given only Claude's turns since`() {
        val rig = AgyRig(tmp)
        writeTranscript(rig, geminiTurn + claudeTurn)
        rig.run(ScriptedAgy(onResume = RIG_RESUMED), extra = listOf("--resume=$SESSION")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            control("sm-1", """{"subtype":"set_model","model":"$GEMINI"}""")
            answer("sm-1")
            send(userMsg("and now?"))
            result()
        }
        assertEquals(emptyList<JsonObject>(), rig.asked("session/new"))
        val prompt = promptTexts(rig)
        assertEquals(2, prompt.size, "the handoff rides ahead of the person's message: $prompt")
        val handoff = prompt[0]
        assertTrue("CLAUDE-QUESTION" in handoff && "CLAUDE-ANSWER" in handoff, handoff)
        assertFalse("GEMINI-QUESTION" in handoff || "GEMINI-ANSWER" in handoff, "agy already has its own turns")
        assertEquals("and now?", prompt[1])
    }

    @Test
    fun `a Gemini session reopened with nothing new since is sent only the person's message`() {
        val rig = AgyRig(tmp)
        writeTranscript(rig, geminiTurn)
        rig.run(ScriptedAgy(onResume = RIG_RESUMED), extra = listOf("--resume=$SESSION")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg("and now?"))
            result()
        }
        assertEquals(listOf("and now?"), promptTexts(rig))
    }

    @Test
    fun `set_model to a Claude model mid-turn ends that turn first, and nothing follows it`() {
        val working = """upd '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Working"}}'
pending="${'$'}id""""
        val rig = AgyRig(tmp)
        var exitCode: Int? = null
        val seen = rig.run(ScriptedAgy(turns = listOf(working), onCancel = """stop "${'$'}pending" cancelled""")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg("hi"))
            next { it.str("type") == "stream_event" && it.obj("event").str("type") == "content_block_delta" }
            control("sm-1", """{"subtype":"set_model","model":"claude-opus-5-5"}""")
            exitCode = withTimeoutOrNull(10_000L) { running.await() }
        }
        assertEquals(0, exitCode, "the session ends by itself, with Desktop's input still open")
        val result = seen.lines.single { it.str("type") == "result" }
        assertEquals("cancelled", result.str("stop_reason"))
        assertEquals(result, seen.lines.last(), "the turn's result is the last line")
        assertFalse(
            seen.lines.any { it.str("type") == "control_response" && it.obj("response").str("request_id") == "sm-1" },
            "the set_model is left for Claude Code to answer",
        )
    }

    @Test
    fun `a model agy does not offer is said in the first turn, and the session names the one that answers`() {
        val rig = AgyRig(tmp)
        val seen = rig.run(ScriptedAgy(), extra = listOf("--model=claude-antigravity--gem-9-gone")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg("hi"))
            result()
            send(userMsg("again"))
            result()
        }
        assertEquals(setOf(GEMINI), seen.lines.filter { it.str("subtype") == "init" }.map { it.str("model") }.toSet())
        val said = seen.lines.filter { it.str("type") == "assistant" }.single().obj("message")
        assertEquals(GEMINI, said.str("model"))
        val text = said.array("content").single().jsonObject.str("text").orEmpty()
        assertTrue("agy offers no model gem-9-gone" in text && GEMINI in text, text)
    }

    @Test
    fun `handoff skips pre-compaction turns and bounds large history so the live prompt is never clipped`() {
        val rig = AgyRig(tmp)
        val preCompaction = listOf(
            """{"parentUuid":null,"isSidechain":false,"type":"user",""" +
                """"message":{"role":"user","content":"ANCIENT-PRE-COMPACT"},"uuid":"old-1"}""",
            """{"type":"system","subtype":"compact_boundary","uuid":"cb-1"}""",
        )
        val manyTurns = (1..25).flatMap { idx ->
            val blob = "界".repeat(3_500)
            listOf(
                """{"parentUuid":null,"isSidechain":false,"type":"user",""" +
                    """"message":{"role":"user","content":"TURN-$idx-$blob"},"uuid":"u-$idx"}""",
                """{"parentUuid":"u-$idx","isSidechain":false,"type":"assistant","message":{"role":"assistant",""" +
                    """"model":"claude-opus-5-5","content":[{"type":"text","text":"ANS-$idx"}]},"uuid":"a-$idx"}""",
            )
        }
        writeTranscript(rig, preCompaction + manyTurns)
        rig.run(ScriptedAgy(), extra = listOf("--resume=$SESSION")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg("TAIL-USER-QUESTION-INTACT"))
            result()
        }
        val prompt = promptTexts(rig)
        assertEquals(2, prompt.size)
        val handoff = prompt[0]
        assertFalse("ANCIENT-PRE-COMPACT" in handoff, "turns before compact_boundary must be dropped")
        assertTrue("Earlier pre-switch turns omitted" in handoff, "omission notice must be present")
        assertTrue("TURN-25-" in handoff, "most recent pre-switch turns must be preserved")
        assertEquals("TAIL-USER-QUESTION-INTACT", prompt[1])
        val totalBytes = prompt.sumOf { it.encodeToByteArray().size } + 1
        assertTrue(totalBytes <= AgyPromptBudget().limitBytes, "combined prompt bytes ($totalBytes) must fit budget")
    }

    @Test
    fun `handoff after a compaction carries its summary and the messages the client kept with it`() {
        val rig = AgyRig(tmp)
        fun user(uuid: String, text: String, extra: String = "") =
            """{"isSidechain":false,"type":"user",$extra"message":{"role":"user","content":"$text"},"uuid":"$uuid"}"""
        writeTranscript(
            rig,
            listOf(
                user("old-1", "DROPPED"),
                user("kept-1", "KEPT"),
                """{"type":"system","subtype":"compact_boundary","uuid":"cb-1",""" +
                    """"compactMetadata":{"preservedMessages":{"uuids":["kept-1"]}}}""",
                user(
                    "sum-1",
                    "This session is being continued from a previous conversation. SUMMARY",
                    """"isCompactSummary":true,""",
                ),
                user("new-1", "SINCE"),
            ),
        )
        rig.run(ScriptedAgy(), extra = listOf("--resume=$SESSION")) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg("go on"))
            result()
        }
        val handoff = promptTexts(rig).first()
        assertFalse("DROPPED" in handoff, handoff)
        val order = listOf("SUMMARY", "KEPT", "SINCE").map(handoff::indexOf)
        assertTrue(order.first() >= 0 && order == order.sorted(), handoff)
    }

    @Test
    fun `oversized single message in Code tab is refused before agy can silently clip its tail`() {
        val rig = AgyRig(tmp)
        val oversized = "A".repeat(AgyPromptBudget().limitBytes.toInt() + 500)
        val seen = rig.run(ScriptedAgy()) {
            control("init-1", """{"subtype":"initialize"}""")
            answer("init-1")
            send(userMsg(oversized))
            result()
        }
        assertEquals(emptyList<JsonObject>(), rig.asked("session/prompt"), "oversized prompt must not be sent to agy")
        val said = seen.lines.filter { it.str("type") == "assistant" }.single().obj("message")
        val text = said.array("content").single().jsonObject.str("text").orEmpty()
        assertTrue("exceeds Antigravity's" in text, text)
    }

    private fun promptTexts(rig: AgyRig): List<String> =
        rig.asked("session/prompt").single().array("prompt").map { it.jsonObject.str("text").orEmpty() }

    private fun writeTranscript(rig: AgyRig, lines: List<String>) {
        val file = rig.transcriptFile(SESSION)
        Files.createDirectories(file.parent)
        Files.writeString(file, lines.joinToString("\n") + "\n")
    }

    private fun userMsg(text: String) =
        """{"type":"user","message":{"role":"user","content":"$text"},"parent_tool_use_id":null,"uuid":"u-9"}"""

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.array(key: String): JsonArray = getValue(key).jsonArray
}

private const val SESSION = "9d7c1d2e-0000-4000-8000-000000000001"
private const val GEMINI = "claude-antigravity--gem-4-neon"

/** A turn on Gemini as the translator keeps it: its reply names the Antigravity model. */
private val geminiTurn = listOf(
    """{"parentUuid":null,"isSidechain":false,"type":"user",""" +
        """"message":{"role":"user","content":"GEMINI-QUESTION"},"uuid":"g1"}""",
    """{"parentUuid":"g1","isSidechain":false,"type":"assistant","message":{"role":"assistant",""" +
        """"model":"$GEMINI","content":[{"type":"text","text":"GEMINI-ANSWER"}]},"uuid":"g2"}""",
)

/** The turn Claude Code ran after it. */
private val claudeTurn = listOf(
    """{"parentUuid":"g2","isSidechain":false,"type":"user",""" +
        """"message":{"role":"user","content":"CLAUDE-QUESTION"},"uuid":"c1"}""",
    """{"parentUuid":"c1","isSidechain":false,"type":"assistant","message":{"role":"assistant",""" +
        """"model":"claude-opus-5-5","content":[{"type":"text","text":"CLAUDE-ANSWER"}]},"uuid":"c2"}""",
)
