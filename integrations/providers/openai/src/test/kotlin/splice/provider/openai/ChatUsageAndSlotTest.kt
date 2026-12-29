// What a head on the chat dialect tells its client of the cache, and which llama-server slot it sends a conversation
// to, over real HTTP on loopback.
package splice.provider.openai

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.dialect.chat.SlotAffinity
import java.nio.file.Path

class ChatUsageAndSlotTest {
    @Test
    fun `a later report that nothing came from the cache replaces an earlier count`(@TempDir tmp: Path) {
        ChatHeadRig(tmp).use { rig ->
            rig.frames = listOf(
                """{"choices":[{"delta":{"content":"ok"}}],"usage":{"prompt_tokens":10,"cached_tokens":8}}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],""" +
                    """"usage":{"prompt_tokens":10,"completion_tokens":1,"cached_tokens":0}}""",
            )

            val reply = rig.turn(USER_TURN)

            val usage = reply.events("message_delta").single().getValue("usage").jsonObject
            assertEquals(JsonPrimitive(0), usage["cache_read_input_tokens"], reply.body)
        }
    }

    @Test
    fun `conversations of system messages alone are told apart by what those say`(@TempDir tmp: Path) {
        ChatHeadRig(tmp, affinity = SlotAffinity { 2 }).use { rig ->
            for (rules in listOf("review the diff", "name the chat", "review the diff")) {
                val reply = rig.turn("""[{"role":"system","content":"$rules"}]""")
                assertEquals(200, reply.status, reply.body)
            }

            assertEquals(listOf(0, 1, 0).map(::JsonPrimitive), rig.asked.map { it["id_slot"] })
        }
    }
}
