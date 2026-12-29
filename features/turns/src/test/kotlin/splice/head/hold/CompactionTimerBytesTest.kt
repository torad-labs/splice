// A compaction's hold is bounded by the timer Claude Code aborts it on, which grows with the request's bytes. A prompt in
// a script of three bytes a character is three times as long as its character count says.
package splice.head.hold

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.CLIENT_WALL_HEADER
import splice.core.client.HOLD_BUDGET_MS
import splice.head.scripted.ClientRequest
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The words Claude Code's compaction request opens its system prompt with. */
private const val COMPACTION_SYSTEM = "You are tasked with summarizing conversations for another agent."

/** 3 MB on the wire, about 750 000 tokens: the client's timer is 1 125 s. Read as 1 MB it would be the 600 s floor. */
private const val CHARACTERS = 1_000_000

/** When a held turn sends again: its limit's reset, and the two seconds a hold waits past it. */
private val RESUMES = 15.minutes + 2.seconds

class CompactionTimerBytesTest {
    @Test
    fun `a compaction in a multibyte script is held for as long as its bytes give the client`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                reply {
                    status(429)
                    header("x-ratelimit-remaining-requests", "0")
                    header("x-ratelimit-reset-requests", "${15.minutes.inWholeSeconds}s")
                    openAiErrorBody("rate_limit_error", "Rate limit reached for this plan.", "rate_limit_exceeded")
                },
                reply { chatAnswer("the summary") },
            )
            val head = chat()

            val stream = head.client.open(
                ClientRequest(
                    text = "漢".repeat(CHARACTERS),
                    extra = buildJsonObject { put("system", COMPACTION_SYSTEM) },
                    headers = mapOf(CLIENT_WALL_HEADER to HOLD_BUDGET_MS.toString()),
                ),
            )
            val held = stream.awaitAnswer { it.notices.isNotEmpty() }
            assertFalse(stream.finished, "the limit lifts inside the client's timer: ${held.describe()}")
            // The turn says it waits before its wait is parked: a clock moved between the two would wake it late.
            withContext(Dispatchers.Default) { while (RESUMES !in time.parkedDues()) delay(2) }
            time.advanceBy(RESUMES)

            val answer = stream.finish()
            assertEquals("the summary", answer.text, answer.describe())
        }
    }
}
