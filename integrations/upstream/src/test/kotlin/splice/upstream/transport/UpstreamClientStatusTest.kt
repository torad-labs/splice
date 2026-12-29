// Helpers shared with the sibling classes live in UpstreamClientRetryFixture.kt.
package splice.upstream.transport

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.upstream.failure.Replies
import java.util.concurrent.atomic.AtomicInteger
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

class UpstreamClientStatusTest {

    @Test
    fun `every failure status no table names retries, so 501 and 409 are not terminal on the first try`() = runTest {
        // V4-62, operator law: "we would retry on any error, no matter what, with different levels of
        // retry and escalation + backoff." A status the head's reader has no row for is sent again, and the
        // budget ends the turn, never the status code. A plain 400 has a row: the request rejected as sent,
        // which no re-send can change.
        for (status in listOf(HttpStatusCode.NotImplemented, HttpStatusCode.Conflict)) {
            val calls = AtomicInteger()
            val engine = MockEngine {
                calls.incrementAndGet()
                respond("nope", status, headersOf())
            }
            assertEnds<UpstreamFailed> { postOnce(clientOver(engine)) }
            assertTrue(calls.get() > 1, "status $status must be retried before giving up, saw ${calls.get()}")
        }
    }

    @Test
    fun `a successful reactive refresh reports exactly one positive auth outcome`() = runTest {
        val calls = AtomicInteger()
        val refreshes = AtomicInteger()
        val observed = AtomicInteger()
        val auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = Credentials.Bearer("token")
            override suspend fun refresh(): Credentials {
                refreshes.incrementAndGet()
                return credentials()
            }

            override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
        }
        val engine = MockEngine {
            if (calls.incrementAndGet() == 1) {
                respond("unauthorized", HttpStatusCode.Unauthorized, headersOf())
            } else {
                respond("ok", HttpStatusCode.OK, headersOf())
            }
        }
        val context = PostContext(
            url = "https://api.example.test/v1",
            auth = auth,
            extraHeaders = { emptyMap() },
            replies = Replies(OpenAiReplies),
            observers = PostObservers(authRefreshObserver = AuthRefreshObserver { observed.incrementAndGet() }),
        )

        assertEquals("ok", clientOver(engine).posted(context, "{}") { "ok" })
        assertEquals(2, calls.get())
        assertEquals(1, refreshes.get())
        assertEquals(1, observed.get())
    }

    @Test
    fun `failed response body is capped before classification`() = runTest {
        val engine = MockEngine {
            respond("x".repeat(100_000), HttpStatusCode.BadRequest, headersOf())
        }
        val failure = assertEnds<UpstreamFailed> { postOnce(clientOver(engine)) }
        assertTrue(failure.evidence.body.orEmpty().length < 70_000)
        assertTrue(failure.evidence.body.orEmpty().endsWith("[… omitted …]"))
    }
}
