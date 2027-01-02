package splice.app.failure

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.wake.SessionResetWake
import splice.app.control.wake.SessionWakeTimers
import splice.core.perf.OutcomeTag
import splice.head.perf.PerfStats
import splice.head.scripted.ClientRequest
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.sessions.http.SessionEnding
import splice.sessions.http.SessionEndingRecovery
import splice.storage.io.AsyncFileIo
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// heads removal, gap 6: what these proved of a held turn by restarting a head on its own port, they prove on the
// gateway's path by restarting the daemon. The runtime that holds the turn is stopped as the daemon stops one, and the
// next daemon's runtime opens over the same files with nothing kept in memory (ScriptedHead.restart). The row a cut
// turn leaves, the time it names and the send that is served afterwards are asserted unchanged.
@OptIn(ExperimentalCoroutinesApi::class)
internal class HeldResetRestartTest : HoldRouteFixtures() {
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a restarted follower wakes at the shared probe after the failed one`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val refused = reply {
                status(503)
                header("Retry-After", "61000")
                openAiErrorBody("upstream_error", "Model temporarily off.", "")
            }
            provider.script(refused, refused, refused, reply { chatAnswer("back") })
            val head = chat()
            val leader = launched(ClientRequest(text = "leader"))
            val follower = launched(ClientRequest(text = "follower"))
            val first = head.client.open(leader)
            eventually { head.heldTurns().size == 1 }
            val second = head.client.open(follower)
            eventually { head.heldTurns().size == 2 }
            time.advanceBy(2.minutes)
            eventually { provider.requests.size == 3 }
            awaitParkedFor(4.minutes)
            assertTrue("leader" in provider.requests.last().body)

            time.advanceBy(1.seconds)
            head.restart()
            first.finish()
            second.finish()
            AsyncFileIo.drain()
            val endings = PerfStats(head.perfFile).endings
            val woke = mutableListOf<String>()
            val wake = SessionResetWake { id, _ -> woke += id }
            val timers = SessionWakeTimers(backgroundScope, time.wall, wake, time.waiter)
            for (id in listOf(leader.session, follower.session)) {
                val row = requireNotNull(endings.endingFor(id))
                assertEquals(OutcomeTag.RESTARTED.wire, row.outcome)
                assertNull(row.resetEpochSeconds)
                val recovery = SessionEndingRecovery(resumeAtMs = requireNotNull(row.resumeEpochSeconds) * 1_000)
                timers.record(id, SessionEnding(row.outcome, row.account, null, row.ts, recovery = recovery))
            }
            runCurrent()
            assertTrue(woke.isEmpty(), "restart at 2:01 must not wake the follower")
            time.advanceBy(118.seconds)
            runCurrent()
            assertTrue(woke.isEmpty(), "no wake before 4:00")
            time.advanceBy(1.seconds)
            runCurrent()
            assertEquals(setOf(leader.session, follower.session), woke.toSet())
            assertEquals("back", head.client.send(follower).text)
            assertEquals(4.minutes, provider.requests.last().at)
        }
    }

    @Test
    fun `a daemon restart retains retry timing on disk and a served retry clears it`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val start = Instant.ofEpochMilli(time.wall())
            val advertised = start.plusSeconds(61_000)
            provider.script(
                reply {
                    status(429)
                    header(
                        "Retry-After",
                        DateTimeFormatter.RFC_1123_DATE_TIME.format(advertised.atOffset(ZoneOffset.UTC)),
                    )
                    openAiErrorBody("rate_limit_error", "Rate limit reached for this plan.", "rate_limit_exceeded")
                },
                reply { chatAnswer("the retry was served") },
            )
            val head = chat()
            val id = "01000000-0000-7000-8000-000000000001"
            val request = ClientRequest(session = id, headers = mapOf("x-splice-client-wall-ms" to "606660000"))
            val stream = head.client.open(request)
            withContext(Dispatchers.Default) {
                withTimeout(10_000) { while (head.heldTurns().isEmpty()) delay(5) }
            }

            head.restart()
            val interrupted = stream.finish()
            assertFalse(interrupted.events.any { it.name == "message_stop" }, interrupted.describe())
            AsyncFileIo.drain()
            val restored = PerfStats(head.perfFile).endings.endingFor(id)
            assertEquals(OutcomeTag.RESTARTED.wire, restored?.outcome)
            assertEquals(start.plusSeconds(120).epochSecond, restored?.resumeEpochSeconds)
            assertNull(restored?.resetEpochSeconds, "Retry-After alone does not state a spent-window reset")
            assertEquals(1, provider.requests.size, "a restart does not send the held request again")

            val answered = head.client.send(request)
            assertEquals("the retry was served", answered.text, answered.describe())
            assertTrue(answered.events.any { it.name == "message_stop" }, answered.describe())
            AsyncFileIo.drain()
            val after = PerfStats(head.perfFile).endings.endingFor(id)
            assertEquals(OutcomeTag.OK.wire, after?.outcome)
            assertNull(after?.resumeEpochSeconds, "a served retry clears its persisted retry horizon")
            assertNull(after?.resetEpochSeconds, "a served retry leaves no quota reset")
        }
    }
}
