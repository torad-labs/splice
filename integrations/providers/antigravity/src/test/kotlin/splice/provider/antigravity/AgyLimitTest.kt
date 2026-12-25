// The transcript of a Gemini turn that the plan's quota ended: marked as Claude Code marks its own limits, so that a
// reader of the conversation can tell it from an answer.
package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

private const val QUOTA =
    "\n⚠ Individual quota reached. Please upgrade your subscription to increase your limits. Resets in 1h2m3s.\n"

internal class AgyLimitTest {
    @TempDir
    lateinit var tmp: Path

    private fun turn(text: String): Pair<JsonObject, List<JsonObject>> {
        val owner = TranscriptOwner("s-1", tmp.toString(), "2.1.328", "claude-desktop")
        val transcript = ClaudeTranscript(tmp.resolve("config"), owner, WallClock { 1_000L })
        val shown = mutableListOf<JsonObject>()
        val turn = AgyTurn(DesktopFrames("s-1"), DesktopOut(shown::add), transcript)
        turn.draw.model = "gemini-made-up"
        turn.update(
            buildJsonObject {
                put("sessionUpdate", "agent_message_chunk")
                putJsonObject("content") { put("text", text) }
            },
        )
        turn.end("end_turn")
        return Json.parseToJsonElement(Files.readAllLines(transcript.file).last()).jsonObject to shown
    }

    @Test
    fun `a spent quota is written as an error with its words and model kept`() {
        val (line, shown) = turn(QUOTA)
        assertEquals(JsonPrimitive(true), line["isApiErrorMessage"])
        assertEquals("rate_limit", line["error"]?.jsonPrimitive?.content)
        val message = line.getValue("message").jsonObject
        assertEquals("gemini-made-up", message["model"]?.jsonPrimitive?.content)
        assertEquals(QUOTA, message.getValue("content").jsonArray.single().jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals(message, shown.last().getValue("message"), "Desktop is shown the same message as before")
    }

    @Test
    fun `an answer that only talks about the quota stays an answer`() {
        listOf(
            "The log says: Individual quota reached. That is why the job stopped.",
            "Individual quota reached. " + "That is what the log says about the job. ".repeat(20),
        ).forEach { said ->
            val (line, _) = turn(said)
            assertNull(line["isApiErrorMessage"])
        }
    }
}
