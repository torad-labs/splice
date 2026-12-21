// Dec 20, 2026, 9:46 PM CT: an API client that is not Claude Code calls the door with its own tools and no session
// id. Every such turn on a Codex model that runs code mode ended with 529 "This turn failed
// because of a fault in splice": the code-mode bridge required a session id and threw. A plain message, with no tools,
// was answered. This drives a codex head in code mode through /v1/messages the way such a client does.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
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

    @Test
    fun `a client whose own tool is named exec is answered, not failed as a fault in splice`(@TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val gpt = ScriptedGpt()
                val ledger = BackendLedger(this, gpt)
                val rig = CodeModeRig.start(this, tmp, ledger, webSocket = false)
                val ownExec = buildJsonArray {
                    add(
                        buildJsonObject {
                            put("name", "exec")
                            put("description", "Runs a shell command on the client.")
                            putJsonObject("input_schema") {
                                put("type", "object")
                                putJsonObject("properties") {}
                            }
                        },
                    )
                }
                val talk = CodeModeConversation("client-session-with-own-exec", "List the files.", ownExec)

                val answer = rig.turn(talk, gpt.answer(ANSWER))

                assertEquals(200, answer.status, answer.describe())
                assertEquals(ANSWER, answer.text, answer.describe())
                // The client's own tool is the one that reaches the model, as an ordinary function: code mode
                // declaring its own `exec` beside it would leave the client's unreachable without saying so.
                val sent = ledger.reads().single().body
                assertTrue("\"name\":\"exec\"" in sent, "the client's own exec reaches the model: $sent")
                assertFalse("\"type\":\"custom\"" in sent, "no code-mode surface beside the client's exec: $sent")
            }
        }
}
