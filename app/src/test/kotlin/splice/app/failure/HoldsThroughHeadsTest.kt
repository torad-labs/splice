// NEW: failure-handling slice 5 (2026-10-27). A turn that meets a limit, an overload with a stated time or a spent
// account holds in the same request until the cause lifts, and continues by itself (final-design.md section 9).
// These routes use a real head
// of each API type in front of the scripted provider, on virtual time, asserting what the provider sees (how many
// requests, and when) and what the person and Claude Code read. Every expected number is the design's own: the
// stagger, the probe schedules, the seven days, the three missed resets and the 30 s margin before the wall.
package splice.app.failure

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.cli.status.StatusReadings
import splice.app.cli.status.StatusTable
import splice.app.provider.HeadReplies
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.core.util.LocalTimeText
import splice.daemonclient.DaemonProbe
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ClientRequest
import splice.head.scripted.Family
import splice.head.scripted.HeadSays
import splice.head.scripted.HeadShape
import splice.head.scripted.ProviderRequest
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.ScriptedLogin
import splice.head.scripted.ScriptedReply
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import splice.head.turn.LiveTurnsByHead
import splice.head.turn.LiveTurnsRoutes
import splice.head.turn.LiveTurnsSource
import splice.head.turn.TurnState
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The prefix every line a person reads opens with. */
private const val PREFIX = "[splice] "

/** The header a launched session names its own client timeout in, which a hold fits inside. */
private const val WALL_HEADER = "x-splice-client-wall-ms"

/** The provider `splice status` reads the held turn on, whose books key is the one the turn is held under. */
private val STATUS_LINEUP = GatewayLineup(
    listOf(GatewayProvider("chat", servedModels = 1, booksKey = "claude-chat")),
)

/** Where the scripted virtual wall clock starts (VirtualTime's default). */
private val START: Instant = Instant.parse("2026-10-26T12:00:00Z")

/** A session launched with slice 5's client timeout, longer than any hold: the whole-turn budget, 7 days, 60 s. */
private val LAUNCHED_WALL: Duration = 15.minutes + 7.days + 60.seconds

private const val PAYMENT_REQUIRED = 402
private const val TOO_MANY_REQUESTS = 429
private const val SERVICE_UNAVAILABLE = 503
private const val KEEPALIVES = 100

/** Kimi's 5-hour limit, verbatim from the 429 of Oct 23 (audit-maps.md:1075). */
private const val KIMI_FIVE_HOUR =
    "You've reached your 5-hour usage limit. Your quota will reset when the current 5-hour window ends. " +
        "To continue now, purchase extra usage or upgrade your plan: " +
        "https://www.kimi.com/membership/subscription?tab=quota"

/** DeepSeek's answer for an account with no balance. */
private const val DEEPSEEK_NO_BALANCE = "Insufficient Balance"

/** The words Claude Code's compaction request opens its system prompt with (CompactClassifier's marker). */
private const val COMPACTION_SYSTEM = "You are tasked with summarizing conversations for another agent."

internal class HoldsThroughHeadsTest : HoldRouteFixtures() {
    @Test
    fun `a five-hour limit holds with one line and thirty-second pings, then continues two seconds after reset`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val reset = START.plusSeconds(10.minutes.inWholeSeconds)
            provider.script(claudeFiveHour(reset), reply { anthropicAnswer("the answer after the reset") })
            val head = anthropic(replies = HeadReplies.claude)

            val stream = head.client.open(launched())
            eventually { stream.soFar().notices.isNotEmpty() }
            awaitParkedFor(10.minutes + 2.seconds)
            assertEquals(1, provider.requests.size, "the limit, and nothing more before the reset")
            runClock(
                2.seconds,
                atMost = 15.minutes,
                afterStep = {
                    val arrived = stream.soFar().arrivals.lastOrNull() ?: Duration.ZERO
                    if (!stream.finished && time.passed() - arrived >= 32.seconds) {
                        // The socket reader stamps arrivals with this clock; consume a due ping before moving it.
                        // The first 2 s tick notices the hold frame before counting its 30 s silence interval.
                        eventually { stream.finished || stream.soFar().arrivals.lastOrNull() != arrived }
                    }
                    awaitRetryAt(10.minutes + 2.seconds) { stream.finished }
                },
            ) { stream.finished }
            val answer = stream.finish()

            assertEquals("the answer after the reset", answer.text, answer.describe())
            assertEquals(2, provider.requests.size, answer.describe())
            assertNear(10.minutes + 2.seconds, provider.requests[1].at, "the request goes 2 s after the reset")
            assertTrue(provider.requests.none { WALL_HEADER in it.headers }, "the session's wall stays with splice")
            val told = lines(answer)
            assertEquals(1, told.size, "one line for the hold: $told")
            assertTrue("5-hour" in told.single(), told.single())
            assertTrue((answer.noticeArrival("5-hour") ?: Duration.INFINITE) <= 1.seconds, "the line comes at once")
            val held = answer.arrivals.filter { it <= provider.requests[1].at }
            val longest = held.zipWithNext { a, b -> b - a }.maxOrNull() ?: Duration.ZERO
            assertTrue(longest <= 32.seconds) {
                val gap = held.zipWithNext().maxByOrNull { (from, until) -> until - from }
                "a ping at least every 30 s while held, the longest gap $longest " +
                    "from=${gap?.first} until=${gap?.second} arrivals=${held.size} " +
                    "resumed_at=${provider.requests[1].at} virtual_now=${time.passed()}"
            }
        }
    }

    @Test
    fun `Muse's soft limit is probed at 15 s and the answer streams as soon as Muse serves`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp) {
                provider.script(museLimited(START.plusSeconds(2.hours.inWholeSeconds)), museAnswer("served at 15 s"))
                val head = responses(replies = HeadReplies.muse)

                val answer = head.client.send(launched())

                assertEquals("served at 15 s", answer.text, answer.describe())
                assertEquals(listOf(Duration.ZERO, 15.seconds), provider.requests.map { it.at })
                assertTrue(lines(answer).single().contains("sooner if the limit lifts"), lines(answer).toString())
            }
        }

    @Test
    fun `two turns held on one soft limit send one probe, and both continue when it is served, a second apart`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val limited = museLimited(START.plusSeconds(2.hours.inWholeSeconds))
            provider.script(limited, limited, museAnswer("first"), museAnswer("second"))
            val head = responses(replies = HeadReplies.muse)

            val first = head.client.open(launched())
            eventually { first.soFar().notices.isNotEmpty() }
            val second = head.client.open(launched())
            eventually { second.soFar().notices.isNotEmpty() }
            runClock(500.milliseconds, atMost = 1.minutes) { first.finished && second.finished }

            assertEquals(setOf("first", "second"), setOf(first.finish().text, second.finish().text))
            assertEquals(4, provider.requests.size, "two limits, one probe and the second turn's send")
            assertNear(15.seconds, provider.requests[2].at, "one probe, at 15 s")
            assertNear(1.seconds, provider.requests[3].at - provider.requests[2].at, "the second turn a second later")
        }
    }

    @Test
    fun `another turn's answer on the same login wakes a held turn`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                limitedFor(3.hours),
                reply { chatAnswer("the other turn") },
                reply { chatAnswer("the held turn") },
            )
            val head = chat()

            val held = head.client.open(launched())
            eventually { held.soFar().notices.isNotEmpty() }
            eventually { head.liveTurns.list().singleOrNull()?.state is TurnState.Held }
            val other = head.client.send(launched())
            // Observe the served-wake stagger before the clock can move past its scheduling point.
            eventually { 1.seconds in time.parkedDues() }
            runClock(500.milliseconds, atMost = 1.minutes) { held.finished }

            assertEquals("the other turn", other.text, other.describe())
            assertEquals("the held turn", held.finish().text, held.finish().describe())
            assertEquals(3, provider.requests.size)
            assertNear(1.seconds, provider.requests[2].at - provider.requests[1].at, "woken, a second after")
        }
    }

    @Test
    fun `a quota reading that turns allowed wakes a held turn`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val reset = START.plusSeconds(2.hours.inWholeSeconds)
            provider.script(claudeFiveHour(reset), reply { anthropicAnswer("the limit lifted") })
            val head = anthropic(replies = HeadReplies.claude, tracksQuota = true)

            val stream = head.client.open(launched())
            eventually { stream.soFar().notices.isNotEmpty() }
            time.advanceBy(5.minutes)
            head.quotaReading(QuotaSnapshot(QuotaWindow(12.0, reset.epochSecond, 18_000L), updatedAt = now()))
            runClock(500.milliseconds, atMost = 10.minutes) { stream.finished }

            assertEquals("the limit lifted", stream.finish().text, stream.finish().describe())
            assertEquals(2, provider.requests.size)
            assertTrue(provider.requests[1].at < 6.minutes, "sent when the reading came: ${provider.requests[1].at}")
        }
    }

    @Test
    fun `a login added during a hold continues the turn on it at once`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                claudeFiveHour(START.plusSeconds(2.hours.inWholeSeconds)),
                reply { anthropicAnswer("on the new login") },
            )
            val head = pooledAnthropic(listOf("first"), replies = HeadReplies.claude)

            val stream = head.client.open(launched())
            eventually { stream.soFar().notices.isNotEmpty() }
            time.advanceBy(3.minutes)
            head.addLogin("joined")
            runClock(500.milliseconds, atMost = 10.minutes) { stream.finished }

            assertEquals("on the new login", stream.finish().text, stream.finish().describe())
            assertEquals(2, provider.requests.size)
            assertTrue(
                ScriptedLogin.of("joined") in bearer(provider.requests[1]),
                provider.requests[1].headers.toString(),
            )
            assertTrue(provider.requests[1].at < 4.minutes, "at once: ${provider.requests[1].at}")
        }
    }

    @Test
    fun `a firm hold whose account is topped up before its reset continues at the next hourly probe`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(limitedFor(3.hours), reply { chatAnswer("topped up") })
            val head = chat()

            val answer = head.client.send(launched())

            assertEquals("topped up", answer.text, answer.describe())
            assertEquals(listOf(Duration.ZERO, 1.hours), provider.requests.map { it.at })
        }
    }

    @Test
    fun `the console's try-now probes a held login at once, and the turn continues when it serves`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(limitedFor(3.hours), reply { chatAnswer("tried now") })
            val head = chat()

            // The console's routes over this head's live turns: what /api/heads/chat/live and its try-now answer.
            val console = LiveTurnsRoutes(
                heads = TurnsHeadLookup { name ->
                    if (name == "chat") listOf(TurnsHead("chat", NoCompaction)) else listOf()
                },
                registry = LiveTurnsSource { LiveTurnsByHead().apply { put("chat", head.liveTurns) } },
            )

            val stream = head.client.open(launched())
            // The hold writes the client's notice before it lists the turn as held (TurnHold.hold: the wait line, then the
            // state), so the wait is on what the console reads, not on the notice: on a loaded CI runner the notice alone had
            // landed when the console was read, and it listed the turn as running (PR #445's ladder, Nov 2 2026). The console
            // lists the turn as held once it is among its login's holds (HeldTurn.hold), so a try-now on the console's word
            // reaches it.
            eventually { "\"held\":true" in console.live("chat").body }
            time.advanceBy(7.minutes)
            assertTrue("\"held\":true" in console.live("chat").body, "the console lists the turn as held")
            assertEquals(HttpStatusCode.OK, console.tryNow("chat", null).status, "one login held")
            // The wake is synchronous; observe its dispatched request before moving virtual time.
            eventually { provider.requests.size == 2 }
            runClock(500.milliseconds, atMost = 20.minutes) { stream.finished }

            assertEquals("tried now", stream.finish().text, stream.finish().describe())
            assertEquals(2, provider.requests.size)
            assertNear(7.minutes, provider.requests[1].at, "probed when asked")
        }
    }

    @Test
    fun `Kimi's 5-hour limit without a stated reset ends once without an automatic probe`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(kimiFiveHour(), reply { anthropicAnswer("the window ended") })
            val kimi = anthropic(replies = HeadReplies.kimi)

            val answer = kimi.client.send(launched())

            assertTrue(Family.P in answer.families(), answer.describe())
            assertTrue("5-hour" in lineOf(answer), answer.describe())
            assertTrue("did not say when it resets" in lineOf(answer), answer.describe())
            assertTrue(answer.notices.isEmpty(), answer.describe())
            assertFalse(answer.completed, answer.describe())
            assertEquals(listOf(Duration.ZERO), provider.requests.map { it.at })
            assertEquals(Duration.ZERO, time.passed())
        }
    }

    @Test
    fun `DeepSeek's 402 holds the turn with one line naming DeepSeek and continues when a probe is served`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(deepSeekNoBalance(), reply { anthropicAnswer("credit added") })
            val head = anthropic(says = HeadSays(providerName = "DeepSeek"))

            val answer = head.client.send(launched())

            assertEquals("credit added", answer.text, answer.describe())
            assertEquals(listOf(Duration.ZERO, 5.minutes), provider.requests.map { it.at })
            val told = lines(answer)
            assertEquals(1, told.size, told.toString())
            assertTrue("DeepSeek" in told.single() && "continues by itself" in told.single(), told.single())
        }
    }
}

internal class HoldBoundsThroughHeadsTest : HoldRouteFixtures() {
    @Test
    fun `a streaming compaction can complete after the estimated hold deadline`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                reply {
                    responsesStart()
                    repeat(34) { responsesText("part "); delay(20.seconds) }
                    responsesText("done")
                    responsesEnd()
                },
            )
            val head = responsesOverWebSocket()
            val stream = head.client.open(compaction().copy(headers = mapOf(WALL_HEADER to "1860000")))
            stream.awaitText("part")
            runClock(5.seconds, atMost = 12.minutes) { stream.finished }
            assertTrue(stream.finished)
            val answer = stream.finish()
            assertEquals("part ".repeat(34) + "done", answer.text, answer.describe())
            assertEquals(1, answer.events.count { it.name == "message_stop" })
            assertEquals(null, answer.error)
        }
    }

    @Test
    fun `an active compaction at the client deadline sends one retryable error and no clean stop`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                reply {
                    responsesStart()
                    repeat(12) { responsesText("partial "); delay(20.seconds) }
                    responsesEnd()
                },
            )
            val head = responsesOverWebSocket()
            val stream = head.client.open(compaction().copy(headers = mapOf(WALL_HEADER to "120000")))
            stream.awaitText("partial")
            runClock(5.seconds, atMost = 2.minutes) { stream.finished }
            assertTrue(stream.finished)
            val answer = stream.finish()
            assertEquals("overloaded_error", answer.error?.type, answer.describe())
            assertEquals(1, answer.events.count { it.name == "error" })
            assertFalse(answer.events.any { it.name == "message_stop" })
            assertFalse("no progress" in lineOf(answer))
        }
    }

    @Test
    fun `a credit hold that reaches seven days ends with the credit line and a status Claude Code does not re-send`(
        @TempDir tmp: Path,
    ) = runTest(timeout = 3.minutes) {
        withScriptedHeads(tmp) {
            provider.script(deepSeekNoBalance())
            val head = anthropic(says = HeadSays(providerName = "DeepSeek"))

            val answer = head.client.send(launched())

            assertTrue(provider.requests.last().at <= 7.days, "${provider.requests.last().at}")
            assertTrue(provider.requests.last().at >= 7.days - 5.minutes, "${provider.requests.last().at}")
            assertTrue("still cannot pay after 7 days" in lineOf(answer), answer.describe())
            assertEquals(setOf(Family.P, Family.T, Family.H), answer.families(), answer.describe())
        }
    }

    @Test
    fun `closing the client during a hold ends it, and nothing more reaches the provider`(@TempDir tmp: Path) =
        runTest {
            withScriptedHeads(tmp, VirtualTime()) {
                provider.script(limitedFor(1.hours), reply { chatAnswer("x") })
                val head = chat()

                val stream = head.client.open(launched())
                eventually { stream.soFar().notices.isNotEmpty() }
                stream.hangUp()
                eventually { head.liveTurns.list().isEmpty() }
                runClock(1.minutes, atMost = 2.hours) { false }

                assertEquals(1, provider.requests.size, "nothing after the close")
            }
        }

    @Test
    fun `a held turn gives back its slot, so a new turn on a full head is admitted`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                limitedFor(3.hours),
                reply { chatAnswer("admitted while the other held") },
                reply { chatAnswer("the held turn") },
            )
            val head = chat(HeadShape(maxInflight = 1, maxQueued = 1))

            val held = head.client.open(launched())
            eventually { held.soFar().notices.isNotEmpty() }
            val other = head.client.send(launched())
            runClock(500.milliseconds, atMost = 1.minutes) { held.finished }

            assertEquals("admitted while the other held", other.text, other.describe())
            assertEquals("the held turn", held.finish().text, held.finish().describe())
        }
    }

    @Test
    fun `a hold longer than the whole-turn budget does not end as a turn cap`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(limitedFor(50.minutes), reply { chatAnswer("after") })
            val head = chat(HeadShape(progressCap = 10.minutes))

            val answer = head.client.send(launched())

            assertEquals("after", answer.text, answer.describe())
            assertEquals(listOf(Duration.ZERO, 50.minutes + 2.seconds), provider.requests.map { it.at })
        }
    }

    @Test
    fun `a limit that misses three stated resets ends with the outlasted-limit line`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                limitedFor(1.hours),
                limitedFor(1.hours),
                limitedFor(1.hours),
                limitedFor(1.hours),
                reply { chatAnswer("not reached") },
            )
            val head = chat()

            val answer = head.client.send(launched())

            assertEquals(4, provider.requests.size, answer.describe())
            assertTrue("did not lift at the times it stated" in lineOf(answer), answer.describe())
            assertTrue(Family.H in answer.families(), answer.describe())
            assertFalse(Family.R in answer.families(), "never re-sent: ${answer.describe()}")
        }
    }

    @Test
    fun `an overload hold that outlasts its stated times ends with the overloaded line and overloaded_error`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(overloadedFor(20.seconds))
            val head = chat()

            val answer = head.client.send(launched())

            // Every answer says 20 s, which the chat API states firmly, so the hold probes only hourly and never
            // before the time it waits for. It goes again 2 s past each time; the sends at 22, 44 and 66 s each meet
            // the cause again after the time it stated, and the third of them ends the turn.
            val sent = listOf(0, 22, 44, 66).map { it.seconds }
            assertEquals(sent, provider.requests.map { it.at }, answer.describe())
            assertTrue("stayed overloaded past the times it stated" in lineOf(answer), answer.describe())
            assertEquals("overloaded_error", answer.error?.type, answer.describe())
        }
    }

    @Test
    fun `a limit more than seven days away ends at once with its date and a status Claude Code does not re-send`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(limitedFor(8.days))
            val head = chat()

            val answer = head.client.send(launched())

            assertEquals(1, provider.requests.size, answer.describe())
            assertEquals("false", answer.shouldRetry, answer.describe())
            assertTrue("longer than a turn can wait" in lineOf(answer), answer.describe())
            assertTrue("Nov 3" in lineOf(answer), "names the date: ${lineOf(answer)}")
        }
    }

    @Test
    fun `a single-login session without a wall header gets a 429 naming its true two-hour reset`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val reset = START.plusSeconds(2.hours.inWholeSeconds)
            provider.script(limitedFor((reset.epochSecond - START.epochSecond).seconds))
            val head = chat()

            val answer = head.client.send()

            assertEquals(1, provider.requests.size, answer.describe())
            assertEquals(TOO_MANY_REQUESTS, answer.status, answer.describe())
            assertNotEquals("false", answer.shouldRetry, answer.describe())
            assertEquals(2.hours.inWholeSeconds.toString(), answer.header("retry-after"), answer.describe())
            assertEquals(reset.epochSecond.toString(), answer.header("anthropic-ratelimit-unified-reset"))
            assertEquals(setOf(Family.L), answer.families(), answer.describe())
            assertTrue("Claude Code retries at that time" in lineOf(answer), answer.describe())
        }
    }

    @Test
    fun `a pooled session gets a thirty-second recheck and its next request uses the joined login`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val reset = START.plusSeconds(2.hours.inWholeSeconds)
            provider.script(claudeFiveHour(reset), claudeFiveHour(reset), reply { anthropicAnswer("on the joined") })
            val head = pooledAnthropic(listOf("first", "second"), replies = HeadReplies.claude)
            val turn = ClientRequest(session = "sess-pooled-wall")

            val refused = head.client.send(turn)
            head.addLogin("joined")
            val again = head.client.send(turn)

            assertEquals(TOO_MANY_REQUESTS, refused.status, refused.describe())
            assertEquals("30", refused.header("retry-after"), refused.describe())
            assertEquals(null, refused.header("anthropic-ratelimit-unified-representative-claim"))
            assertEquals(reset.epochSecond.toString(), refused.header("anthropic-ratelimit-unified-5h-reset"))
            assertTrue(
                "is at its usage limit; the first reached its 5-hour limit" in lineOf(refused),
                refused.describe(),
            )
            assertTrue("checks again in 30 seconds" in lineOf(refused), refused.describe())
            assertTrue("Oct 26, 9:00 AM" in lineOf(refused), "the true reset: ${lineOf(refused)}")
            assertEquals("on the joined", again.text, again.describe())
            assertTrue(ScriptedLogin.of("joined") in bearer(provider.requests.last()))
        }
    }

    @Test
    fun `a pooled mixed-window limit handoff names the first login's window truthfully and omits representative-claim`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val laterFiveHour = START.plusSeconds(4.hours.inWholeSeconds)
            val soonerWeekly = START.plusSeconds(2.hours.inWholeSeconds)
            provider.script(claudeFiveHour(laterFiveHour), claudeWeekly(soonerWeekly))
            val head = pooledAnthropic(listOf("first", "second"), replies = HeadReplies.claude)

            val refused = head.client.send(ClientRequest(session = "sess-pooled-weekly"))

            assertEquals(TOO_MANY_REQUESTS, refused.status, refused.describe())
            assertEquals("30", refused.header("retry-after"), refused.describe())
            assertEquals((START.epochSecond + 30).toString(), refused.header("anthropic-ratelimit-unified-reset"))
            assertEquals(null, refused.header("anthropic-ratelimit-unified-representative-claim"))
            assertEquals(soonerWeekly.epochSecond.toString(), refused.header("anthropic-ratelimit-unified-7d-reset"))
            assertTrue(
                "is at its usage limit; the first reached its weekly limit" in lineOf(refused),
                refused.describe(),
            )
            assertFalse("Every " in lineOf(refused) && "login reached its weekly limit" in lineOf(refused))
            assertTrue("checks again in 30 seconds" in lineOf(refused), refused.describe())
        }
    }

    @Test
    fun `a single-login weekly limit handoff emits representative-claim seven_day with its true reset`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val reset = START.plusSeconds(3.days.inWholeSeconds)
            provider.script(claudeWeekly(reset))
            val head = anthropic(replies = HeadReplies.claude)

            val refused = head.client.send()

            assertEquals(TOO_MANY_REQUESTS, refused.status, refused.describe())
            assertEquals(reset.epochSecond.toString(), refused.header("anthropic-ratelimit-unified-reset"))
            assertEquals("seven_day", refused.header("anthropic-ratelimit-unified-representative-claim"))
            assertEquals(reset.epochSecond.toString(), refused.header("anthropic-ratelimit-unified-7d-reset"))
            assertTrue("reached its weekly limit" in lineOf(refused), refused.describe())
        }
    }

    @Test
    fun `an unstated Kimi limit ends promptly without an automatic probe`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(kimiFiveHour())
            val kimi = anthropic(replies = HeadReplies.kimi)
            val turn = ClientRequest(session = "sess-unstated-wall", headers = mapOf(WALL_HEADER to "960000"))

            val answer = kimi.client.send(turn)

            assertEquals(400, answer.status, answer.describe())
            assertTrue(Family.P in answer.families(), answer.describe())
            assertTrue("5-hour" in lineOf(answer), answer.describe())
            assertTrue("did not say when it resets" in lineOf(answer), answer.describe())
            assertTrue(answer.notices.isEmpty(), answer.describe())
            assertFalse(answer.completed, answer.describe())
            assertEquals(listOf(Duration.ZERO), provider.requests.map { it.at })
            assertEquals(Duration.ZERO, time.passed())
        }
    }

    @Test
    fun `a compaction at a stated five-hour limit gets a 429 and sends nothing at the reset`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val reset = START.plusSeconds(2.hours.inWholeSeconds)
            provider.script(claudeFiveHour(reset), reply { anthropicAnswer("not reached") })
            val head = anthropic(replies = HeadReplies.claude)

            val stream = head.client.open(launched(compaction()))
            eventually { stream.finished }
            runClock(5.minutes, atMost = 3.hours) { false }
            val answer = stream.finish()

            assertEquals(TOO_MANY_REQUESTS, answer.status, answer.describe())
            assertEquals(1, provider.requests.size, "nothing at the reset")
        }
    }

    @Test
    fun `a compaction held within its timer whose client closes ends the hold, and nothing more reaches the provider`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(kimiFiveHour(60.seconds), reply { anthropicAnswer("not reached") })
            val kimi = anthropic(replies = HeadReplies.kimi)

            val stream = kimi.client.open(launched(compaction()))
            eventually { stream.soFar().notices.isNotEmpty() }
            stream.hangUp()
            eventually { kimi.liveTurns.list().isEmpty() }
            runClock(1.minutes, atMost = 2.hours) { false }

            assertEquals(1, provider.requests.size, "nothing after the close")
        }
    }

    @Test
    fun `a wait that reaches 10 s commits and shows its line when it starts`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val overloaded = reply {
                status(SERVICE_UNAVAILABLE)
                openAiErrorBody("server_error", "The server is overloaded.", "overloaded")
            }
            provider.script(overloaded, overloaded, overloaded, overloaded, reply { chatAnswer("after the waits") })
            val head = chat()

            val stream = head.client.open(launched())
            runClock(1.seconds, atMost = 2.minutes) { provider.requests.size >= 4 }
            // The text arrives now, but noticeArrival needs the signature emitted when this block closes.
            // Observe the text before advancing its wait; verify the completed signed notice below.
            eventually { stream.soFar().events.any { "15 seconds" in it.data } }
            runClock(1.seconds, atMost = 2.minutes) { stream.finished }
            val answer = stream.finish()

            // The burst waits 2, 4 and 8 s in silence; the fourth overload opens the 15 s wait, whose line commits the
            // stream as it is written, 14 s in, and reaches the client then rather than with the answer.
            assertEquals("after the waits", answer.text, answer.describe())
            val told = answer.noticeArrival("15 seconds") ?: Duration.INFINITE
            assertNear(provider.requests[3].at, told, "the line arrives when its wait starts")
            assertTrue(told < provider.requests[4].at, "and before the wait it names ends: $told")
        }
    }

    @Test
    fun `a provider sending only keepalive comments holds the turn until the session's wall, which it ends 30 s before`(
        @TempDir tmp: Path,
    ) = runTest {
        // The provider keepalives and the session wall share a manually stepped clock.
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(reply { repeat(KEEPALIVES) { keepalive(); delay(20.seconds) } })
            val head = chat(HeadShape(progressCap = 5.minutes))
            val turn = ClientRequest(headers = mapOf(WALL_HEADER to "960000"))

            val stream = head.client.open(turn)
            // open() starts I/O on real dispatchers. Keep virtual time at zero until the head consumes the first
            // keepalive, so the request-relative session wall cannot start after runClock has already advanced.
            eventually { stream.finished || head.liveTurns.list().any { it.silence.seenOutput } }
            runClock(5.seconds, atMost = 16.minutes) { stream.finished }
            assertTrue(stream.finished) {
                val observed = stream.soFar()
                val live = head.liveTurns.list().singleOrNull()
                "the live provider is held until the session wall; " +
                    "clock=${time.passed()} nextDue=${time.nextDue()} parked=${time.parkedNow()} " +
                    "requests=${provider.requests.size} firstRequestAt=${provider.requests.firstOrNull()?.at} " +
                    "phase=${live?.state?.javaClass?.simpleName} silence=${live?.silence} " +
                    "watchdogHeld=${head.log.any { "holding the turn until its session's wall" in it }} " +
                    "status=${observed.status} events=${observed.events.size} cut=${observed.cut} " +
                    "readFailed=${observed.failure != null}"
            }
            val answer = stream.finish()

            assertTrue(
                "reached this session's time limit" in lineOf(answer),
                "${lineOf(answer)} at ${answer.arrivals.last()}",
            )
            assertEquals("", answer.text, "transport traffic cannot produce a model answer")
            assertFalse(answer.events.any { it.name == "message_stop" }, "a progress timeout cannot finish cleanly")
            val ended = answer.arrivals.last()
            assertTrue(ended >= 930.seconds && ended < 960.seconds, "ended 30 s before the 960 s wall, at $ended")
        }
    }

    @Test
    fun `status shows a held turn with its reset and its share of the heap`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            val reset = START.plusSeconds(3.hours.inWholeSeconds)
            provider.script(limitedFor((reset.epochSecond - START.epochSecond).seconds), reply { chatAnswer("x") })
            val head = chat()

            val stream = head.client.open(launched())
            eventually { stream.soFar().notices.isNotEmpty() }
            // The turn says it waits before it is listed: it is listed once a try-now can reach it.
            eventually { head.heldTurns().isNotEmpty() }

            val held = head.heldTurns().single()
            assertEquals(reset.epochSecond, held.untilEpochSeconds)
            assertTrue(held.heapBytes > 0, "its request's share of the heap: ${held.heapBytes}")
            // What `splice status` prints from /health's word for this head.
            val health = DaemonProbe.parseHealth(
                """{"version":"x","heldTurns":{"claude-chat":[{"untilEpochSeconds":${reset.epochSecond},""" +
                    """"login":"${held.login}","cause":"${held.cause}","heapBytes":${held.heapBytes}}]}}""",
            )
            val times = LocalTimeText(ZoneId.of("America/Chicago"))
            val row = StatusTable(CliPalette(ColorDepth.NONE), times = times).lines(
                STATUS_LINEUP,
                StatusReadings(held = health.held),
            )[1]
            assertTrue("1 turn held until ${times.at(reset.epochSecond)}" in row, row)
            assertTrue(" MB kept" in row, row)
            stream.hangUp()
        }
    }
}

/** Provider replies shared by the hold routes. */
internal abstract class HoldReplyFixtures {

    /** Claude's 429 on a spent 5-hour window: the unified family names the window and its reset. */
    protected fun claudeFiveHour(resetsAt: Instant): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        header("anthropic-ratelimit-unified-status", "rejected")
        header("anthropic-ratelimit-unified-representative-claim", "five_hour")
        header("anthropic-ratelimit-unified-reset", resetsAt.epochSecond.toString())
        anthropicErrorBody("rate_limit_error", "This request would exceed your account's rate limit.")
    }

    /** Claude's 429 on a spent 7-day window: the unified family names seven_day and its reset. */
    protected fun claudeWeekly(resetsAt: Instant): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        header("anthropic-ratelimit-unified-status", "rejected")
        header("anthropic-ratelimit-unified-representative-claim", "seven_day")
        header("anthropic-ratelimit-unified-reset", resetsAt.epochSecond.toString())
        anthropicErrorBody("rate_limit_error", "This request would exceed your account's rate limit.")
    }

    protected fun kimiFiveHour(retryAfter: Duration? = null): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        retryAfter?.let { header("Retry-After", it.inWholeSeconds.toString()) }
        anthropicErrorBody("rate_limit_error", KIMI_FIVE_HOUR)
    }

    protected fun deepSeekNoBalance(): ScriptedReply = reply {
        status(PAYMENT_REQUIRED)
        anthropicErrorBody("invalid_request_error", DEEPSEEK_NO_BALANCE)
    }

    /** Muse's 429, whose body states a soft reset in epoch seconds. */
    protected fun museLimited(resetsAt: Instant): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        body(
            """{"error":{"message":"Usage window spent.","type":"rate_limit_error",""" +
                """"resets_at":${resetsAt.epochSecond}}}""",
        )
    }

    protected fun museAnswer(text: String): ScriptedReply = reply { responsesAnswer(text) }

    /** A 429 naming the reset of its exhausted request bucket. */
    protected fun limitedFor(period: Duration): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        header("x-ratelimit-remaining-requests", "0")
        header("x-ratelimit-reset-requests", "${period.inWholeSeconds}s")
        openAiErrorBody("rate_limit_error", "Rate limit reached for this plan.", "rate_limit_exceeded")
    }

    protected fun overloadedFor(wait: Duration): ScriptedReply = reply {
        status(SERVICE_UNAVAILABLE)
        header("Retry-After", wait.inWholeSeconds.toString())
        openAiErrorBody("server_error", "The server is overloaded.", "overloaded")
    }
}

/** The launched client and virtual-clock controls shared by the hold routes. */
internal abstract class HoldRouteFixtures : HoldReplyFixtures() {

    /** A request from a session launched with slice 5's client timeout. */
    protected fun launched(request: ClientRequest = ClientRequest()): ClientRequest =
        request.copy(headers = request.headers + (WALL_HEADER to LAUNCHED_WALL.inWholeMilliseconds.toString()))

    /** Claude Code's compaction request. */
    protected fun compaction(): ClientRequest =
        ClientRequest(extra = buildJsonObject { put("system", COMPACTION_SYSTEM) })

    protected fun ScriptedHeads.now(): Long = START.toEpochMilli() + time.passed().inWholeMilliseconds

    /** Moves the virtual clock to the next time something waits for, at most [step] at a time, once the head has
     *  settled after the last move, until [done] or [atMost]. A send a wake starts reaches the provider at the time
     *  it was due, not a step later: the clock does not move again until each wait the move woke has answered.
     *  With [pacing] false the clock does not stop at a keepalive pinger's ticks, which come every two seconds whatever
     *  the turn waits for: a test about a turn that waits minutes steps by its waits, not by 4 000 pings, each of which
     *  costs the real time a settle takes. */
    protected suspend fun ScriptedHeads.runClock(
        step: Duration,
        atMost: Duration,
        pacing: Boolean = true,
        afterStep: suspend () -> Unit = {},
        done: () -> Boolean,
    ) =
        withContext(Dispatchers.Default) {
            while (!done() && time.passed() < atMost) {
                settle()
                val now = time.passed()
                val next = minOf(time.nextDue(pacing) ?: (now + step), now + step, atMost)
                val seen = answers()
                val woken = time.advanceCountingWoken((next - now).coerceAtLeast(Duration.ZERO))
                if (woken > 0) {
                    val answered = withTimeoutOrNull(ANSWER_MS) {
                        while (!done() && answers() < seen + woken) delay(POLL_MS)
                        true
                    }
                    // An unanswered wake must fail here; moving time again would hide the unsettled fixture.
                    assertTrue(answered == true) {
                        "stage=virtual_clock_wake_unanswered from=$now until=$next woken=$woken " +
                            "answers_before=$seen answers_now=${answers()} done=${done()} " +
                            "parked=${time.parkedNow()} next_due=${time.nextDue()} wait_guard_ms=$ANSWER_MS"
                    }
                }
                afterStep()
            }
        }

    /** What a woken wait does that the test can see: park again, or send the provider a request. Counted together,
     *  since each woken wait does at least one of them unless the turn ends. */
    private fun ScriptedHeads.answers(): Long = time.parksSoFar() + provider.requests.size

    /** Waits in real time until the head has gone quiet: no wait parked or woken and no request sent for a few polls. */
    private suspend fun ScriptedHeads.settle() {
        var seen = Triple(time.parkedNow(), time.parksSoFar(), provider.requests.size)
        var quiet = 0
        while (quiet < SETTLE_POLLS) {
            delay(POLL_MS)
            val now = Triple(time.parkedNow(), time.parksSoFar(), provider.requests.size)
            if (now == seen) quiet++ else quiet = 0
            seen = now
        }
    }

    /** Waits in real time until a wait is parked on the virtual clock for [due], before the test moves the clock.
     *  A held turn says it waits, then reads the clock and parks for what is left of its wait: a clock moved between
     *  the two makes it park for [due] from the later time and wake a step late, and the test then waits in real time
     *  for a send that only the clock's next step can bring. */
    protected suspend fun ScriptedHeads.awaitParkedFor(due: Duration) = eventually { due in time.parkedDues() }

    /** At [due] the woken hold sends its retry over loopback; let it land before advancing the clock (#619). */
    protected suspend fun ScriptedHeads.awaitRetryAt(due: Duration, finished: () -> Boolean) {
        if (finished() || time.passed() < due) return
        if (provider.requests.size < 2) eventually { finished() || provider.requests.size >= 2 }
    }

    /** Waits in real time, a few seconds at most, for [check]. */
    protected suspend fun eventually(check: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(EVENTUALLY_MS) {
            while (!check()) delay(POLL_MS)
        }
    }

    protected fun assertNear(expected: Duration, actual: Duration, what: String) {
        assertTrue(actual >= expected && actual <= expected + 1.seconds, "$what: expected $expected, got $actual")
    }

    protected fun bearer(request: ProviderRequest): String =
        request.headers["authorization"] ?: request.headers["x-api-key"].orEmpty()

    /** The lines splice wrote into the answer's notice blocks. */
    protected fun lines(answer: ClientAnswer): List<String> = answer.notices.filter { it.startsWith(PREFIX) }

    /** The line the client was given: an in-band error event's message, or the error body of a status. */
    protected fun lineOf(answer: ClientAnswer): String = answer.error?.message.orEmpty()

    /** A head whose compactions the console reads nothing of. */
    protected object NoCompaction : HeadCompactSource {
        override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
    }

    private companion object {
        const val SETTLE_POLLS = 5
        const val POLL_MS = 2L
        const val EVENTUALLY_MS = 10_000L

        /** How long, in real time, a woken wait gets to park again or send before the clock moves on without it. A
         *  wait that ends its loop does neither, and costs this once. */
        const val ANSWER_MS = 2_000L
    }
}
