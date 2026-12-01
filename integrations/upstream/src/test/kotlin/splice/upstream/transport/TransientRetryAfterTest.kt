package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.failure.FailureCause
import splice.core.failure.Position
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.TurnRetry
import splice.upstream.TurnWaits
import splice.upstream.failure.Replies
import splice.upstream.retry.HoldAsk
import splice.upstream.retry.HoldEnd
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.retry.RetryLedger
import splice.upstream.testing.OpenAiTestReplies
import java.time.Instant

class TransientRetryAfterTest {
    private val said = "The model is off until Wed 08:30 CT."
    private val body = """{"error":{"message":"$said"}}"""
    private var now = 0L
    private val clock = ElapsedClock { now }
    private val wall = WallClock { now }
    private val cooldown = RateLimitCooldown(clock, wall)
    private val notices = mutableListOf<String>()
    private val context = PostContext(
        url = "https://api.example.test/v1",
        auth = fakeAuth,
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiTestReplies),
        limits = PostLimits(rateLimitCooldown = cooldown),
        observers = PostObservers(onRetry = { notices += it }),
    )

    private fun http(status: Int) = HttpClient(
        MockEngine {
            if (now < 120_000L) {
                respond(body, HttpStatusCode.fromValue(status), headersOf("Retry-After", "61000"))
            } else {
                respond("model is back", HttpStatusCode.OK)
            }
        },
    )

    private fun client(http: HttpClient) =
        UpstreamClient(totalTimeoutMs = 300_000L, client = http, clock = clock, pacing = RetryPacing(wall = wall))

    @ParameterizedTest
    @ValueSource(ints = [429, 503, 529])
    fun `a held turn asks again at two minutes and receives the recovered answer`(status: Int) = runTest {
        val waits = object : TurnWaits {
            override suspend fun wait(afterMs: Long, cause: FailureCause, at: Position) = error("expected a hold")

            override suspend fun hold(ask: HoldAsk): HoldEnd {
                assertEquals(Instant.ofEpochSecond(120), ask.until)
                now = requireNotNull(ask.until).toEpochMilli()
                return HoldEnd.RESUME
            }
        }
        val limits = PostLimits(retry = TurnRetry(RetryLedger(), waits))
        http(status).use {
            val answer = client(it).posted(context.copy(limits = limits), "{}") { response ->
                response.bodyTextLimited(100)
            }
            assertEquals("model is back", answer)
        }
        assertTrue(notices.any { "Retry-After" in it && "clamped to 120000ms" in it })
    }

    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun `a later pooled turn can use the same login without a restart`(status: Int) = runTest {
        http(status).use {
            val client = client(it)
            val failure = assertEnds<UpstreamFailed> { client.posted(context, "{}") { error("still down") } }
            assertEquals(said, failure.cause.said?.text)
            assertEquals(61_000_000L, failure.evidence.retryAfterMs)
            assertEquals(120_000L, cooldown.remainingMs())
            assertEquals(if (status == 429) 120_000L else 0L, cooldown.providerUnavailableForMs())
            now = 120_000L
            assertEquals(0L, cooldown.unavailableForMs())
            assertEquals(0L, cooldown.providerUnavailableForMs())
            assertEquals("model is back", client.posted(context, "{}") { response -> response.bodyTextLimited(100) })
        }
    }
}
