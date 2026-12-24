// NEW: V4-174 — the wire observer sits INSIDE the retry loop, so every SEND is its own record:
// the body exactly as encoded, the headers as assembled but with the credential redacted, the
// status and headers that came back or the transport failure that ended it, numbered in the order
// they left. Pinned against the mock engine's own request log, so "what the observer says was
// sent" is compared with what the transport was handed.
package splice.upstream.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import splice.core.util.ElapsedClock
import splice.core.util.Utf8Digest
import splice.upstream.BodyAmendment
import splice.upstream.Waiter
import splice.upstream.failure.Replies
import splice.upstream.sse.WireAttempt
import splice.upstream.sse.WireObserver
import java.io.IOException
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

/** Holds the unreachable schedule's first wait (1 s) and not its second (2 s): two sends. */
private const val ONE_UNREACHABLE_WAIT_MS = 1_500L

/** Holds the overload schedule's first wait (2 s) and not its second (4 s): two sends. */
private const val ONE_OVERLOAD_WAIT_MS = 3_000L

class UpstreamClientWireObserverTest {

    private class Recording : WireObserver {
        val attempts = mutableListOf<WireAttempt>()
        override fun attempted(attempt: WireAttempt) {
            attempts += attempt
        }
    }

    /** A client whose time stands still, so [totalMs] alone says how many of the engine's waits a post can hold. */
    private fun client(engine: MockEngine, totalMs: Long = 5_000) = UpstreamClient(
        totalTimeoutMs = totalMs,
        client = HttpClient(engine),
        pacing = RetryPacing(waiter = Waiter { }),
        clock = ElapsedClock { 0L },
    )

    private fun context(wire: WireObserver, amend: BodyAmendment = BodyAmendment { _, _, _ -> null }) = PostContext(
        url = "https://api.example.test/v1/messages",
        auth = fakeAuth,
        extraHeaders = { mapOf("anthropic-version" to "2023-06-01", "X-Session-Token" to "sess-secret") },
        replies = Replies(OpenAiReplies),
        recovery = PostRecovery(amendBodyOnFailure = amend),
        observers = PostObservers(wire = wire),
    )

    @Test
    fun `one send, as it left and as it came back - credential redacted, body exact`() = runBlocking {
        val engine = MockEngine { respond("ok", HttpStatusCode.OK, headersOf("x-request-id", "req-7")) }
        val wire = Recording()

        client(engine).posted(context(wire), """{"model":"m","messages":[]}""") { "done" }

        val attempt = wire.attempts.single()
        assertEquals(1, attempt.attempt)
        assertEquals("https://api.example.test/v1/messages", attempt.request.url)
        assertEquals("""{"model":"m","messages":[]}""", attempt.request.body)
        val sent = engine.requestHistory.single().body.toByteArray()
        assertEquals("""{"model":"m","messages":[]}""", sent.decodeToString(), "the transport was handed the same")
        assertEquals(Utf8Digest().of(sent), attempt.request.bodySha256, "the digest is of the bytes sent")
        assertNull(attempt.request.encoding)
        assertEquals(HeaderRedaction.REDACTED, attempt.request.headers["x-api-key"], "the credential never crosses")
        assertEquals(HeaderRedaction.REDACTED, attempt.request.headers["X-Session-Token"], "a token-named extra too")
        assertEquals("2023-06-01", attempt.request.headers["anthropic-version"], "a plain header rides whole")
        assertEquals(200, attempt.response.status)
        assertEquals("req-7", attempt.response.headers["x-request-id"])
        assertNull(attempt.response.errorText, "a 2xx body is the stream the caller consumed, not an error text")
        assertNull(attempt.failure)
        assertTrue(attempt.durationMs >= 0)
    }

    @Test
    fun `a retried send is a second record - the failed one keeps its status and error body`() = runBlocking {
        var calls = 0
        val engine = MockEngine {
            calls += 1
            if (calls == 1) respond("""{"error":"busy"}""", HttpStatusCode.ServiceUnavailable) else respond("ok")
        }
        val wire = Recording()

        client(engine).posted(context(wire), "{}") { "done" }

        assertEquals(listOf(1, 2), wire.attempts.map { it.attempt })
        assertEquals(503, wire.attempts[0].response.status)
        assertEquals("""{"error":"busy"}""", wire.attempts[0].response.errorText)
        assertEquals(200, wire.attempts[1].response.status)
        assertNull(wire.attempts[1].response.errorText)
    }

    @Test
    fun `the amended resend records the AMENDED body, not the round's first draft`() = runBlocking {
        var calls = 0
        val engine = MockEngine {
            calls += 1
            if (calls == 1) respond("""{"error":"stale"}""", HttpStatusCode.BadRequest) else respond("ok")
        }
        val wire = Recording()
        val amend = BodyAmendment { status, _, body -> if (status == 400) body.replace("v1", "v2") else null }

        client(engine).posted(context(wire, amend), """{"draft":"v1"}""") { "done" }

        val bodies = listOf("""{"draft":"v1"}""", """{"draft":"v2"}""")
        assertEquals(bodies, wire.attempts.map { it.request.body })
        assertEquals(bodies.map { Utf8Digest().of(it) }, wire.attempts.map { it.request.bodySha256 })
        assertEquals(listOf(400, 200), wire.attempts.map { it.response.status })
    }

    @Test
    fun `a transport failure is a record with no status and the failure named`() {
        val engine = MockEngine { throw IOException("connection reset by peer") }
        val wire = Recording()

        assertThrows<IOException> {
            runBlocking { client(engine, ONE_UNREACHABLE_WAIT_MS).posted(context(wire), "{}") { error("never") } }
        }

        assertEquals(listOf(1, 2), wire.attempts.map { it.attempt }, "every send, the retried one included")
        wire.attempts.forEach { attempt ->
            assertNull(attempt.response.status)
            assertEquals("IOException: connection reset by peer", attempt.failure)
            assertEquals("{}", attempt.request.body)
        }
    }

    @Test
    fun `an exhausted retry budget still leaves every send on record`() {
        val engine = MockEngine { respond("no", HttpStatusCode.ServiceUnavailable) }
        val wire = Recording()

        assertEnds<UpstreamFailed> {
            runBlocking { client(engine, ONE_OVERLOAD_WAIT_MS).posted(context(wire), "{}") { error("never") } }
        }

        assertEquals(listOf(503, 503), wire.attempts.map { it.response.status })
    }
}
