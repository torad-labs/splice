// Dec 20, 2026, 9:46 PM CT: Campaign's workers call the door with their own tools and no session id, as any API client
// that is not Claude Code does. Every such turn on a Codex model that runs code mode ended with 529 "This turn failed
// because of a fault in splice": the code-mode bridge required a session id and threw. A plain message, with no tools,
// was answered. This drives a codex head in code mode through /v1/messages the way such a client does.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val ANSWER = "synthetic answer to a client with no session"

class CodeModeNoSessionTest {
    @Test
    fun `a client that sends tools and no session id is answered, with its tools sent directly`(@TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val gpt = ScriptedGpt()
                val ledger = BackendLedger(this, gpt)
                val rig = CodeModeRig.start(this, tmp, ledger, webSocket = false)
                // An empty session sends no session header.
                val talk = CodeModeConversation(session = "", opening = "Claim the next card.")

                val answer = rig.turn(talk, gpt.answer(ANSWER))

                assertEquals(200, answer.status, answer.describe())
                assertEquals(ANSWER, answer.text, answer.describe())
                val sent = ledger.reads().single().body
                assertTrue("\"Read\"" in sent, "the client's tool reaches the model: $sent")
                assertFalse("\"name\":\"exec\"" in sent, "no code-mode surface without a session: $sent")
            }
        }
}
