// NEW: failure-handling slice 0. Pins the wire every failure ending writes today, so the slice 1 refactor (one
// typed cause, one wire table) cannot change it: the status, the error type and x-should-retry, read as the
// family they put the client in, and never a word. Slices 4 and 5 rewrite these rows as they change them.
//
// Every expected value is read from today's table, never from a run:
//  - before content, RATE_LIMIT and a non-permanent API_ERROR are wired as OVERLOADED, and after content the type
//    is left alone (SseEmitter.kt:317-353);
//  - a stream=false answer carries the status its type maps to (CollectingTerminal.kt:156-164);
//  - a full gate answers 529 overloaded_error (AdmissionResponses.kt:50-56);
//  - an overflow found before the status went out answers 400 with x-should-retry false (TurnStreamer.kt:209-213,
//    PendingSse's Overflow decision);
//  - the operator's stop seals as INVALID_REQUEST and a restart as OVERLOADED (CancellationSeal.kt:127-146);
//  - a passthrough head reads Anthropic's api_error event as API_ERROR (PassthroughTerminalState.kt:68-82).
//
// Failure-handling slice 4 read every row here against the record-backed table and changed none: the P and T rows it
// was told to rewrite (the overflow before content and the console stop mid-answer) already answer what section 11
// chose — 400 invalid_request_error with x-should-retry false, and the cause's own type after content.
package splice.head.scripted

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val TOO_MANY_REQUESTS = 429

class TodayWireCharacterizationTest {
    @Test
    fun `a non-stream unnamed throttle stays retryable when the turn cannot wait longer`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    status(TOO_MANY_REQUESTS)
                    openAiErrorBody("requests", "Rate limit reached.", "rate_limit_exceeded")
                },
            )

            val answer = chat().client.send(ClientRequest(stream = false))

            assertEquals(TOO_MANY_REQUESTS, answer.status, answer.describe())
            assertEquals("rate_limit_error", answer.error?.type, answer.describe())
            // A non-stream 429 permits a resend unless the retry header vetoes it.
            assertNull(answer.shouldRetry, answer.describe())
            assertFalse(answer.error?.message.orEmpty().contains("usage limit"), answer.describe())
            assertTrue(provider.requests.size in 2..8, "retry inside the shared short-throttle budget")
        }
    }
}
