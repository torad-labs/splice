// The llama-server slot of a turn that fails while its request is being built, as the next conversation meets it.
package splice.provider.openai

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayNow
import splice.dialect.chat.SlotAffinity
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class ChatSlotReleaseTest {
    @Test
    fun `a turn that fails while it is built gives its slot back to the next conversation`(@TempDir tmp: Path) {
        val unreadable = AtomicBoolean(true)
        val display = ReasoningDisplayNow {
            check(!unreadable.get()) { "the display setting cannot be read" }
            ReasoningDisplay.TEXT
        }
        ChatHeadRig(tmp, display, SlotAffinity { 1 }).use { rig ->
            val failed = rig.turn(USER_TURN, session = "sess-1")
            assertNotEquals(200, failed.status, failed.body)
            assertEquals(0, rig.asked.size, "the failed turn never reached the server")

            unreadable.set(false)
            val served = rig.turn(USER_TURN, session = "sess-2")

            assertEquals(200, served.status, served.body)
            assertEquals(JsonPrimitive(0), rig.asked.single()["id_slot"], "the server's only slot is free again")
        }
    }
}
