package splice.app.failure

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.head.scripted.ClientRequest
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class TransientRetryAfterThroughHeadsTest : HoldRouteFixtures() {
    @ParameterizedTest
    @ValueSource(ints = [429, 503, 529])
    fun `two held turns share repeated probes until a real answer wakes both`(status: Int, @TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp, VirtualTime()) {
                val refused = reply {
                    status(status)
                    header("Retry-After", "61200")
                    openAiErrorBody("upstream_error", "The model is off until Wed 08:30 CT.", "")
                }
                // Two first sends, then four unsuccessful probes. A probe is not a missed reset.
                provider.script(refused, refused, refused, refused, refused, refused, reply { chatAnswer("back") })
                val head = chat()
                val first = head.client.open(launched())
                eventually { head.heldTurns().size == 1 }
                val second = head.client.open(launched())
                eventually { head.heldTurns().size == 2 }

                repeat(5) { n ->
                    val due = (2 * (n + 1)).minutes
                    runClock(10.seconds, atMost = due, pacing = false) { false }
                    eventually { provider.requests.size >= n + 3 }
                    assertEquals(due, provider.requests[n + 2].at)
                }
                // The first 200 sends the follower a served wake, not another probe two minutes later.
                awaitParkedFor(10.minutes + 1.seconds)
                time.advanceBy(1.seconds)
                assertEquals("back", first.finish().text)
                assertEquals("back", second.finish().text)
                assertEquals(
                    listOf(0, 0, 120, 240, 360, 480, 600, 601).map { it.seconds },
                    provider.requests.map { it.at },
                )
                assertTrue(head.heldTurns().isEmpty())
            }
        }

    @Test
    fun `Retry-After cannot turn an exhausted token bucket into a transient probe`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    status(429)
                    header("Retry-After", "3600")
                    header("x-ratelimit-remaining-tokens", "0")
                    header("x-ratelimit-reset-tokens", "1h")
                    openAiErrorBody("rate_limit_error", "Token bucket exhausted.", "rate_limit_exceeded")
                },
            )
            val answer = chat().client.send(ClientRequest(stream = false))
            assertEquals(429, answer.status, answer.describe())
            assertEquals("3600", answer.header("retry-after"), answer.describe())
            assertEquals(1, provider.requests.size)
        }
    }
}
