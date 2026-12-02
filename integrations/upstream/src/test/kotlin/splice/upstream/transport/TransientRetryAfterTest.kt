package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.failure.Replies
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.testing.OpenAiTestReplies
import java.time.Instant

class TransientRetryAfterTest {
    private val said = "The model is off until Wed 08:30 CT."
    private val body = """{"error":{"message":"$said"}}"""
    private var now = 0L
    private val clock = ElapsedClock { now }
    private val wall = WallClock { now }
    private val cooldown = RateLimitCooldown(clock, wall)
    private val context = PostContext(
        url = "https://api.example.test/v1",
        auth = fakeAuth,
        extraHeaders = { emptyMap() },
        replies = Replies(OpenAiTestReplies),
        limits = PostLimits(rateLimitCooldown = cooldown),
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
    @ValueSource(ints = [429, 503])
    fun `a later pooled turn can use the same login without a restart`(status: Int) = runTest {
        http(status).use {
            val client = client(it)
            val failure = assertEnds<UpstreamFailed> { client.posted(context, "{}") { error("still down") } }
            assertEquals(said, failure.cause.said?.text)
            assertEquals(Instant.ofEpochSecond(61_000), failure.cause.resumeAt)
            assertEquals(61_000_000L, failure.evidence.retryAfterMs)
            assertEquals(120_000L, cooldown.remainingMs())
            assertEquals(if (status == 429) 120_000L else 0L, cooldown.unavailableForMs())
            assertEquals(0L, cooldown.providerUnavailableForMs())
            now = 120_000L
            assertEquals(0L, cooldown.unavailableForMs())
            assertEquals(0L, cooldown.providerUnavailableForMs())
            assertEquals("model is back", client.posted(context, "{}") { response -> response.bodyTextLimited(100) })
        }
    }
}
