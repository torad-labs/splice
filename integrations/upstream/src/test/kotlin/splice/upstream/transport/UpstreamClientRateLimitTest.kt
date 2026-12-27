// NEW: V4-63 split of UpstreamClientRetryPolicyTest.kt, the ratelimit family. Pure move: every
// test below is byte-identical to its original, same name, no assertion changes. Helpers shared with
// the sibling classes live in UpstreamClientRetryFixture.kt.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.ElapsedClock
import splice.upstream.Waiter
import splice.upstream.failure.Replies
import splice.upstream.retry.RateLimitCooldown
import java.util.concurrent.atomic.AtomicInteger
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

class NativeRateLimitHeadersTest {

    @Test
    fun `a posted request cannot clear a later refusal even at the same clock tick`() = runTest {
        for (advance in listOf(0L, 1L)) {
            var elapsed = 0L
            var requests = 0
            val posted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val cooldown = RateLimitCooldown(ElapsedClock { elapsed })
            val engine = MockEngine {
                if (requests++ == 0) {
                    posted.complete(Unit)
                    release.await()
                    respond("synthetic success", HttpStatusCode.OK)
                } else {
                    respond(NATIVE_REFUSAL, HttpStatusCode.TooManyRequests, headersOf("Retry-After", "60"))
                }
            }
            val http = HttpClient(engine)
            val client = UpstreamClient(
                totalTimeoutMs = 30_000L,
                client = http,
                clock = ElapsedClock { elapsed },
            )
            fun context() = PostContext(
                url = "https://api.example.test/v1",
                auth = fakeAuth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiReplies),
                limits = PostLimits(rateLimitCooldown = cooldown),
            )
            try {
                val older = async { client.posted(context(), "{}") { "ok" } }
                posted.await()
                elapsed += advance
                assertEnds<UpstreamFailed> { client.posted(context(), "{}") { error("unreachable") } }
                val horizon = cooldown.remainingMs()
                val selection = cooldown.unavailableForMs()
                val reset = cooldown.providerUnavailableForMs()
                assertTrue(horizon > 0L && selection > 0L, "the newer refusal holds the login locally")
                assertEquals(0L, reset, "no quota reset was stated")
                release.complete(Unit)
                assertEquals("ok", older.await())

                assertEquals(horizon, cooldown.remainingMs(), "late headers cannot erase the newer refusal")
                assertEquals(selection, cooldown.unavailableForMs())
                assertEquals(reset, cooldown.providerUnavailableForMs())
                elapsed += horizon
                assertEquals(0L, cooldown.remainingMs(), "the original horizon expires without being extended")
            } finally {
                release.complete(Unit)
                http.close()
            }
        }
    }
}

private const val NATIVE_REFUSAL = """{"type":"error","error":{"type":"rate_limit_error",""" +
    """"message":"synthetic refusal","resets_in_seconds":3600}}"""

class UpstreamClientRateLimitTest {

    @Test
    fun `an access refusal reports its original HTTP status without a quota header`() = runTest {
        val answers = mutableListOf<Pair<Int, Long>>()
        val engine = MockEngine {
            respond(
                """{"error":{"code":"permission_denied","message":"synthetic access denied"}}""",
                HttpStatusCode.Forbidden,
            )
        }
        val client = UpstreamClient(totalTimeoutMs = 30_000L, client = HttpClient(engine))
        val context = PostContext(
            "https://api.example.test/v1",
            fakeAuth,
            { emptyMap() },
            replies = Replies(OpenAiReplies),
        ).also {
            it.providerAnswerObserver = ProviderAnswerObserver { status, at -> answers += status to at }
        }
        val failure = assertEnds<UpstreamFailed> { client.posted(context, "{}") { error("unreachable") } }
        assertEquals(403, failure.evidence.status)
        assertTrue(answers.isNotEmpty())
        assertTrue(answers.all { it.first == 403 && it.second > 0L })
    }

    @Test
    fun `an older accepted stream cannot erase a later native refusal when its body finishes`() = runTest {
        val accepted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val native = """{"type":"error","error":{"type":"rate_limit_error","message":"synthetic refusal"}}"""
        val engine = MockEngine {
            if (requests++ == 0) {
                respond("synthetic success", HttpStatusCode.OK, headersOf())
            } else {
                respond(native, HttpStatusCode.TooManyRequests, headersOf("x-should-retry", "true"))
            }
        }
        val client = UpstreamClient(
            totalTimeoutMs = 30_000L,
            client = HttpClient(engine),
            // This context conservatively marks content emitted, so its bare 429 cannot resend the request.
            pacing = RetryPacing(waiter = Waiter { }),
            clock = ElapsedClock { 0L },
        )
        fun context() = PostContext(
            url = "https://api.example.test/v1",
            auth = fakeAuth,
            extraHeaders = { emptyMap() },
            replies = Replies(OpenAiReplies),
        )
        val answers = mutableListOf<Pair<Int, Long>>()
        fun observedContext() = context().also {
            it.providerAnswerObserver = ProviderAnswerObserver { status, at -> answers += status to at }
        }
        val older = async {
            client.posted(observedContext(), "{}") {
                accepted.complete(Unit)
                release.await()
                "ok"
            }
        }
        accepted.await()
        assertEquals(listOf(200), answers.map { it.first }, "header acceptance is visible while its body is held")
        assertEnds<UpstreamFailed> { client.posted(observedContext(), "{}") { error("unreachable") } }
        release.complete(Unit)
        assertEquals("ok", older.await())
        assertEquals(
            listOf(200, 429),
            answers.map { it.first },
            "every send of the refused post is an answer, and completion is not one",
        )
        assertTrue(answers.all { it.second > 0L })
        assertTrue(answers[1].second >= answers[0].second)
        assertTrue(client.rateLimitedForMs > 0L, "the login still reads limited after the older body finishes")
    }

    @Test
    fun `a non-429 with a wait past the floor ends at once, keeps its status and marks its login limited`() = runTest {
        var elapsed = 0L
        val waits = mutableListOf<Long>()
        val calls = AtomicInteger()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond("server busy", HttpStatusCode.ServiceUnavailable, headersOf("Retry-After", "60"))
        }
        val client = UpstreamClient(
            totalTimeoutMs = 90_000L,
            client = HttpClient(engine),
            pacing = RetryPacing(
                waiter = Waiter { ms ->
                    waits += ms
                    elapsed += ms
                },
            ),
            clock = ElapsedClock { elapsed },
        )
        val observer = assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(503, observer.evidence.status)
        assertEquals("server busy", observer.evidence.body)
        assertEquals(1, calls.get(), "60 s is past the 15 s floor: held to it, which ends the turn at once")
        assertEquals(emptyList<Long>(), waits)
        assertEquals(60_000L, client.rateLimitedForMs)
    }

    @Test
    fun `a non-pooled bare 429 with no stated reset ends after bounded retries and arms`() = runTest {
        val calls = AtomicInteger()
        val capture = Capture()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond("slow down", HttpStatusCode.TooManyRequests, headersOf())
        }
        val client = UpstreamClient(
            totalTimeoutMs = 900_000L,
            client = HttpClient(engine),
            pacing = RetryPacing(waiter = Waiter { ms -> capture.waits.add(ms) }),
            clock = ElapsedClock { 0L },
        )
        val failure = assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L), capture.waits)
        assertEquals(429, failure.evidence.status)
        assertEquals("slow down", failure.evidence.body)
        assertTrue(client.rateLimitedForMs > 0L, "exhaustion arms the horizon")
    }

    @Test
    fun `overflowing retry-after saturates instead of wrapping negative`() = runTest {
        // DR-47: seconds*1000 past Long.MAX wrapped NEGATIVE, which read as "tiny pushback" — the
        // give-up branch never fired, the curve retried on a negative floor, and the cooldown armed
        // an already-expired horizon. Saturation turns it into the absurd-pushback case above: one
        // attempt, with the login's horizon clamped at the NF-01 ceiling.
        var elapsed = 0L
        val calls = AtomicInteger()
        val capture = Capture()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond("busy", HttpStatusCode.ServiceUnavailable, headersOf("Retry-After", "9223372036854775808"))
        }
        val client = clientOver(engine, capture, clock = { elapsed })
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(1, calls.get(), "saturated pushback must give up, not retry on a wrapped-negative floor")
        assertTrue(capture.waits.isEmpty())
        assertEquals(120_000L, client.rateLimitedForMs)
        elapsed += 121_000L
        assertEquals(0L, client.rateLimitedForMs, "the saturated horizon is bounded and expires")
    }

    @Test
    fun `http-date retry-after in the past clamps to zero`() = runTest {
        // NF-04: a stale date must not arm anything (negative deltas clamp to 0) — and must not
        // be treated as garbage either (no accidental 20s default via the null path).
        var now = 0L
        val calls = AtomicInteger()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond(
                "slow down",
                HttpStatusCode.TooManyRequests,
                headersOf("Retry-After", "Wed, 21 Oct 2020 07:28:00 GMT"),
            )
        }
        val client = clientOver(engine, clock = { now })
        // V4-48: a zero-length pushback is still a pushback, so the turn spends its retry budget on
        // it — but a past date must still ARM NOTHING, which is NF-04's actual claim and is what the
        // second turn proves: nothing carried over, so it reaches upstream again.
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(3, calls.get(), "a zero-length backoff spends the retry budget, not the exit")
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(6, calls.get(), "a past date clamps to 0 — no cooldown, no 20s fallback")
    }

    @Test
    fun `a bare throttle never caches a terminal verdict for the next turn`() = runTest {
        var now = 0L
        var available = false
        val engine = MockEngine {
            if (available) {
                respond("answer", HttpStatusCode.OK)
            } else {
                respond("""{"detail":"Rate limit exceeded"}""", HttpStatusCode.TooManyRequests, headersOf())
            }
        }
        val client = clientOver(engine, clock = { now })
        val first = assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(429, first.evidence.status)
        assertEquals(20_000L, client.rateLimitedForMs, "no Retry-After: the 20s default")
        available = true
        now += 1L
        assertEquals("ok", postOnce(client), "recovered quota is usable before the steering cooldown expires")
        assertEquals(0L, client.rateLimitedForMs)
    }

    @Test
    fun `retry-after below the cooldown ceiling gives up at once and arms its full pushback`() = runTest {
        // NF-01 REWRITE of the old honour-the-full-pushback pin: below MAX_RATE_LIMIT_COOLDOWN_MS
        // the served value still wins verbatim; only horizons past the ceiling clamp (next test).
        var now = 0L
        val calls = AtomicInteger()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond("slow down", HttpStatusCode.TooManyRequests, headersOf("Retry-After", "30"))
        }
        val client = clientOver(engine, clock = { now })
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(1, calls.get()) // 30 s is past the 15 s floor: held to it, which ends the turn at once, ARMED
        assertEquals(30_000L, client.rateLimitedForMs, "the served 30s, verbatim")
        now += 25_000 // past the 20s default but inside the served 30s
        assertEquals(5_000L, client.rateLimitedForMs)
        now += 6_000 // past the 30s Retry-After
        assertEquals(0L, client.rateLimitedForMs)
    }

    @Test
    fun `a multi-day retry-after arms a horizon no longer than the cooldown ceiling`() = runTest {
        // NF-01: one 86400s pushback (ChatGPT quota resets legitimately run to days — 142h
        // observed 2026-07-26) must not poison the head permanently. The armed horizon clamps to
        // MAX_RATE_LIMIT_COOLDOWN_MS (120s); the TRUE pushback still reaches the caller in the
        // surfaced upstream body.
        var now = 0L
        val calls = AtomicInteger()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond(
                """{"detail":"Rate limit exceeded","resets_in_seconds":86400}""",
                HttpStatusCode.TooManyRequests,
                headersOf("Retry-After", "86400"),
            )
        }
        val client = clientOver(engine, clock = { now })
        val armed = assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(1, calls.get())
        val armedBody = armed.evidence.body.orEmpty()
        assertTrue(armedBody.contains("86400"), "true pushback surfaces in the upstream body: $armedBody")
        assertEquals(120_000L, client.rateLimitedForMs, "the horizon clamps to the ceiling, not 24h")
        now += 121_000
        assertEquals(0L, client.rateLimitedForMs)
    }

    // UP-001: Retry-After on a non-retryable non-429 governs that request only. Retryable 408/5xx
    // still mark their login limited, without writing account-selection unavailability.

    @Test
    fun `a non-retryable 403 with a long retry-after does not arm the shared cooldown`() = runTest {
        val calls = AtomicInteger()
        val engine = MockEngine {
            calls.incrementAndGet()
            respond("forbidden", HttpStatusCode.Forbidden, headersOf("Retry-After", "30"))
        }
        val client = clientOver(engine, clock = { 0L })
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(1, calls.get())
        assertEquals(0L, client.rateLimitedForMs, "a 403 must never arm the shared rate-limit cooldown")
        // proven not-wedged: the very next call reaches upstream immediately, no fail-fast
        assertEnds<UpstreamFailed> { postOnce(client) }
        assertEquals(2, calls.get())
    }

    // HD-19 REWRITE. These three replaced two tests that asserted `minOf(200L shl it, 10_000L)`
    // equals `minOf(200L shl it, 10_000L)` — the arithmetic was re-derived in the assertion because
    // the only way to observe the shipped lambda was to sleep through it, so every other test in
    // this file overrode `backoff` with a no-op and the production curve was covered NOWHERE. With
    // the Waiter seam the shipped lambda runs and the wait it requested is the assertion; the tests
    // are exact instead of tautological, and still cost no wall-clock time.
}
