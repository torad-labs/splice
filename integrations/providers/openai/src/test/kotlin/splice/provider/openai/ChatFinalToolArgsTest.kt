// A tool call an OpenAI-compatible server streams without a name and then repeats whole on its final message, as
// Claude Code gets it from the head.
package splice.provider.openai

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ChatFinalToolArgsTest {
    @Test
    fun `a call that never names its tool still gets the complete input its final message carries`(@TempDir tmp: Path) {
        ChatHeadRig(tmp).use { rig ->
            // The stream carries the call's id and the start of its input; the final message repeats the call with
            // its whole input. Neither names the tool.
            rig.frames = listOf(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"t1","function":{"arguments":"{"}}]}}]}""",
                """{"choices":[{"message":{"role":"assistant","tool_calls":[""" +
                    """{"id":"t1","type":"function","function":{"arguments":"{}"}}]},""" +
                    """"finish_reason":"tool_calls"}],$BILL}""",
            )

            val reply = rig.turn(USER_TURN)

            val opened = reply.events("content_block_start").map { it.getValue("content_block").jsonObject }
            assertEquals(listOf("tool_use"), opened.map { it.getValue("type").jsonPrimitive.content }, reply.body)
            assertEquals("t1", opened.single().getValue("id").jsonPrimitive.content)
            assertEquals("tool", opened.single().getValue("name").jsonPrimitive.content)
            val input = reply.events("content_block_delta").map { it.getValue("delta").jsonObject }
                .joinToString("") { it.getValue("partial_json").jsonPrimitive.content }
            assertEquals("{}", input, reply.body)
            val ended = reply.events("message_delta").single().getValue("delta").jsonObject
            assertEquals("tool_use", ended.getValue("stop_reason").jsonPrimitive.content, reply.body)
        }
    }
}
