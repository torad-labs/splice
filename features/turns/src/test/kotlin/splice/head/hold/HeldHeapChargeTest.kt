// What a held turn keeps in memory is what the heap budget charges its request, the number status and the console show.
// The request's characters are neither its bytes on the wire nor the parsed request that stays in memory.
package splice.head.hold

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.CLIENT_WALL_HEADER
import splice.core.client.HOLD_BUDGET_MS
import splice.core.memory.HeapWeights
import splice.head.scripted.ClientRequest
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import kotlin.time.Duration.Companion.hours

private const val CHARACTERS = 1_000

/** Three bytes a character, as UTF-8 writes the text below. */
private const val TEXT_BYTES = 3L * CHARACTERS

class HeldHeapChargeTest {
    @Test
    fun `a held turn reports what its request is charged on the heap`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                reply {
                    status(429)
                    header("x-ratelimit-remaining-requests", "0")
                    header("x-ratelimit-reset-requests", "${1.hours.inWholeSeconds}s")
                    openAiErrorBody("rate_limit_error", "Rate limit reached for this plan.", "rate_limit_exceeded")
                },
            )
            val head = chat()
            val stream = head.client.open(
                ClientRequest(
                    text = "漢".repeat(CHARACTERS),
                    headers = mapOf(CLIENT_WALL_HEADER to HOLD_BUDGET_MS.toString()),
                ),
            )
            // The turn says it waits before it is listed as held.
            stream.awaitAnswer { it.notices.isNotEmpty() }
            withContext(Dispatchers.Default) { while (head.heldTurns().isEmpty()) delay(2) }

            val reported = head.heldTurns().single().heapBytes
            val charged = HeapWeights.request(TEXT_BYTES)
            assertTrue(reported >= charged, "reported $reported bytes, and the text alone is charged $charged")
            stream.hangUp()
        }
    }
}
