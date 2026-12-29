// A round that dies mid-stream is carried on for a fold model as for any other, and the turn's row says so: how many
// times it was carried on, and whether that sent the request whole again.
package splice.head.round

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.ReasoningDisplay
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.stream.FoldConfig
import splice.head.TestResponsesProvider
import splice.head.awaitPerfRow
import splice.head.scripted.HeadShape
import splice.head.scripted.ReplyScript
import splice.head.scripted.ScriptedHead
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val FOLD_MODEL = "gpt-5.6-luna"
private const val ANSWER = "carried to its end"
private const val SERVER_FAILURE =
    """{"type":"response.failed","response":{"error":{"code":"server_error","message":"synthetic failure"}}}"""

class FoldReanchorCountTest {
    @Test
    fun `a fold round carried on from its reasoning is counted on the turn's row`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val row = rowAfterFailedRound { responsesReasoning("ENC-ONE") }

            assertTrue("ENC-ONE" in provider.requests.last().body, "round 2 carries round 1's reasoning on")
            assertEquals("1", row["reanchors"]?.toString(), "$row")
            assertNull(row["reanchors_from_scratch"], "$row")
        }
    }

    @Test
    fun `a fold round sent whole again is counted as one from scratch`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val row = rowAfterFailedRound {
                responsesStart()
                responsesText("a draft the client never saw")
            }

            assertEquals("1", row["reanchors"]?.toString(), "$row")
            assertEquals("1", row["reanchors_from_scratch"]?.toString(), "$row")
        }
    }

    /** The perf row of a turn whose first round plays [opening] and then fails, and whose second round answers. */
    private suspend fun ScriptedHeads.rowAfterFailedRound(opening: ReplyScript.() -> Unit): JsonObject {
        provider.script(
            reply {
                opening()
                event(SERVER_FAILURE)
            },
            reply { responsesAnswer(ANSWER) },
        )
        val head = foldHead()

        val answer = head.client.send()

        assertEquals(ANSWER, answer.text, answer.describe())
        assertEquals(2, provider.requests.size, "the failed round is carried on once")
        val row = checkNotNull(awaitPerfRow(head.perfFile) { true }) { "the turn wrote no row" }
        return Json.parseToJsonElement(row).jsonObject
    }

    private suspend fun ScriptedHeads.foldHead(): ScriptedHead =
        custom("fold", HeadShape(model = FOLD_MODEL)) { tuning, log ->
            TestResponsesProvider(
                tuning,
                ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
                fold = FoldConfig(models = setOf(FOLD_MODEL), markerText = "Continue thinking..."),
                log = log,
            )
        }
}
