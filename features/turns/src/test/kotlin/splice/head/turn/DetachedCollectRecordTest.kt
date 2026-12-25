// NEW: Dec 24, 2026. A stream:false turn whose client hangs up runs on detached, is billed, and must leave the same
// record as any other turn. Its call ended with nothing to write yet, and the drive's own ending was then dropped: no
// perf row, no spend, no turn.end event and no trace. Its upstream failing was recorded as the client's doing, and the
// client's waiting re-send was told splice failed.
package splice.head.turn

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.OutcomeTag
import splice.core.turn.CONN_RESET_OUTCOME
import splice.head.perfRows
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedHead
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

/** How often the test looks again at the head's log, in real time, and how many looks make twenty seconds. */
private const val LOOK_AGAIN_MS = 10L
private const val MAX_LOOKS = 2_000

private const val SESSION = "hung-up-session"

class DetachedCollectRecordTest {
    private val request = ClientRequest(stream = false, session = SESSION)

    @Test
    fun `a non-stream turn that outlives its client writes its one perf row when it finishes`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { hold(); responsesAnswer("finished after the hang-up") })
            val head = responses()
            leaveMidTurn(head)

            provider.release()
            awaitLog(head, "detached non-stream turn finished")

            assertEquals(listOf(OutcomeTag.OK.wire), outcomes(head))
        }
    }

    @Test
    fun `a detached turn that loses its upstream records and answers the connection failure`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            // Every send meets a connection that closes before answering, until the turn's waits for it run out.
            provider.script(reply { hold(); cut() })
            val head = responses()
            leaveMidTurn(head)
            val resend = head.client.open(request)
            awaitLog(head, "retry matches a detached one")

            provider.release()
            val answer = resend.finish()
            awaitLog(head, "detached non-stream turn ended without a clean answer")

            val said = answer.error?.message.orEmpty()
            assertTrue("closed the connection before answering" in said, answer.describe())
            assertTrue(CONN_RESET_OUTCOME in outcomes(head), "${outcomes(head)}")
            assertTrue(OutcomeTag.CLIENT_ABORT.wire !in outcomes(head), "${outcomes(head)}")
        }
    }

    /** Sends the request, and hangs up once the provider holds it. */
    private suspend fun ScriptedHeads.leaveMidTurn(head: ScriptedHead) {
        val first = head.client.open(request)
        val _ = provider.awaitRequests(1)
        first.hangUp()
        awaitLog(head, "non-stream turn's client left mid-turn")
    }

    /** The outcome of each perf row the session's turns wrote, in order. */
    private fun outcomes(head: ScriptedHead): List<String> = perfRows(head.perfFile)
        .map { Json.parseToJsonElement(it).jsonObject }
        .filter { text(it, "session_id") == SESSION }
        .map { text(it, "outcome").orEmpty() }

    private fun text(row: JsonObject, key: String): String? = row[key]?.jsonPrimitive?.content

    /** Returns once [fragment] is in [head]'s log: a detached drive signals nothing else. */
    private suspend fun awaitLog(head: ScriptedHead, fragment: String) {
        withContext(Dispatchers.Default) {
            repeat(MAX_LOOKS) {
                if (head.log.any { fragment in it }) return@withContext
                delay(LOOK_AGAIN_MS)
            }
            fail<Unit>("the head never logged \"$fragment\":\n${head.log.joinToString("\n")}")
        }
    }
}
