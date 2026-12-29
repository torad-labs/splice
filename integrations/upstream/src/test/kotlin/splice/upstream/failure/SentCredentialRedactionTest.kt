package splice.upstream.failure

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.HeadVoice
import splice.core.failure.LoginOwner
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.ProviderErrors
import splice.core.util.ElapsedClock
import splice.topology.ERROR_MESSAGES_WHOLE
import splice.upstream.RoundBody
import splice.upstream.StreamRead
import splice.upstream.Waiter
import splice.upstream.sse.WireAttempt
import splice.upstream.sse.WireObserver
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostObservers
import splice.upstream.transport.RetryPacing
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamFailed
import splice.upstream.transport.UpstreamPost
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import splice.upstream.testing.OpenAiTestReplies as OpenAiReplies

class SentCredentialRedactionTest {
    private val nonStandardSecrets = listOf(
        "tok_abc!def-99",
        "a1b2-c3d4-e5f6-g7h8-i9j0",
        "custom:secret/42",
        """sec"ret\42""",
    )

    private fun jsonError(message: String): String =
        """{"error":{"type":"invalid_request_error","message":${JsonPrimitive(message)}}}"""

    private fun reply(status: Int, body: String, creds: Credentials): FailedReply = FailedReply(
        status = status,
        headers = emptyMap(),
        body = body,
        owner = LoginOwner.SPLICE,
        sent = ForeignCredential.sentKey(creds),
        answeredAt = Instant.EPOCH,
    )

    @Test
    fun `non-standard sent credentials echoed in 4xx and 5xx bodies are masked in client quotes and diagnostics`() {
        val voice = HeadVoice("custom", "custom login", clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
        val at = Position(Moment.BEFORE_COMMIT, streamBegan = false)
        val statuses = listOf(
            HTTP_BAD_REQUEST,
            HTTP_UNAUTHORIZED,
            HTTP_FORBIDDEN,
            HTTP_INTERNAL_ERROR,
            HTTP_BAD_GATEWAY,
        )

        nonStandardSecrets.forEachIndexed { idx, secret ->
            val creds = if (idx % 2 == 0) Credentials.ApiKey(secret) else Credentials.Bearer(secret)
            val filteredProvider = "redaction-filtered-$idx"
            val wholeProvider = "redaction-whole-$idx"
            val filteredReplies = Replies(OpenAiReplies).recording(filteredProvider)
            val wholeReplies = Replies(OpenAiReplies).words(ERROR_MESSAGES_WHOLE).recording(wholeProvider)

            statuses.forEach { status ->
                val body = jsonError("Rejected credential $secret while checking workspace access")

                val filteredCause = filteredReplies.http(reply(status, body, creds))
                val filteredLine = voice.anyTurn.ending(filteredCause, at).text
                val filteredDiag = ProviderErrors.of(filteredProvider)?.message.orEmpty()
                assertFalse(secret in filteredCause.said?.text.orEmpty(), "filtered said leaked $secret")
                assertFalse(secret in filteredLine, "filtered client line leaked $secret: $filteredLine")
                assertFalse(secret in filteredDiag, "filtered diagnostic leaked $secret: $filteredDiag")

                val wholeCause = wholeReplies.http(reply(status, body, creds))
                val wholeLine = voice.anyTurn.ending(wholeCause, at).text
                val wholeDiag = ProviderErrors.of(wholeProvider)?.message.orEmpty()
                assertFalse(secret in wholeCause.said?.text.orEmpty(), "whole said leaked $secret")
                assertFalse(secret in wholeLine, "whole client line leaked $secret: $wholeLine")
                assertFalse(secret in wholeDiag, "whole diagnostic leaked $secret: $wholeDiag")
                assertTrue(
                    "Rejected credential" in wholeCause.said?.text.orEmpty(),
                    "non-secret prose should survive in whole mode: ${wholeCause.said?.text}",
                )
            }
        }
    }

    @Test
    fun `error body containing only the sent credential yields no client quote and empty diagnostic`() {
        val sentValue = listOf("fixture", "only", "value", "99").joinToString("_")
        val creds = Credentials.ApiKey(sentValue)
        val filteredKey = "redaction-only-filtered"
        val wholeKey = "redaction-only-whole"

        val filtered = Replies(OpenAiReplies).recording(filteredKey)
            .http(reply(HTTP_UNAUTHORIZED, jsonError(sentValue), creds))
        val whole = Replies(OpenAiReplies).words(ERROR_MESSAGES_WHOLE).recording(wholeKey)
            .http(reply(HTTP_UNAUTHORIZED, jsonError(sentValue), creds))

        assertNull(filtered.said, "filtered said must be null when only the secret was echoed")
        assertNull(whole.said, "whole said must be null when only the secret was echoed")
        assertEquals("", ProviderErrors.of(filteredKey)?.message)
        assertEquals("", ProviderErrors.of(wholeKey)?.message)
    }

    @Test
    fun `plain-text 5xx and truncation-boundary echoes never leak the sent credential or its prefix`() {
        val sentValue = listOf("fixture", "boundary", "99x").joinToString("_")
        val creds = Credentials.Bearer(sentValue)
        val plainKey = "redaction-plain-500"
        val boundaryKey = "redaction-boundary-400"

        val plainCause = Replies(OpenAiReplies).recording(plainKey)
            .http(reply(HTTP_INTERNAL_ERROR, "Gateway refused credential $sentValue on backend node", creds))
        assertFalse(sentValue in plainCause.said?.text.orEmpty(), "${plainCause.said?.text}")
        val shown = "${reply(HTTP_INTERNAL_ERROR, "Gateway refused credential $sentValue", creds)}"
        assertTrue("Gateway refused credential" in shown, shown)
        assertFalse(sentValue in shown, shown)
        assertFalse(sentValue in ProviderErrors.of(plainKey)?.message.orEmpty())

        val padding = "word ".repeat(BOUNDARY_WORDS)
        val boundaryCause = Replies(OpenAiReplies).recording(boundaryKey)
            .http(reply(HTTP_BAD_REQUEST, jsonError("${padding}bad $sentValue after limit"), creds))
        val said = boundaryCause.said?.text.orEmpty()
        assertFalse("fixture_boundary" in said, "truncated secret prefix leaked: $said")
        assertFalse("fixture_boundary" in ProviderErrors.of(boundaryKey)?.message.orEmpty())
    }

    @Test
    fun `upstream transport masks exact sent credential across cause, evidence, diagnostics, and wire observer`() =
        runBlocking {
            val sentValue = listOf("fixture", "wire!echo-77").joinToString("_")
            val providerKey = "redaction-transport-test"
            val auth = object : RefreshableAuthProvider {
                override suspend fun credentials(): Credentials = Credentials.ApiKey(sentValue)
                override suspend fun refresh(): Credentials = credentials()
                override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
            }
            val attempts = mutableListOf<WireAttempt>()
            val engine = MockEngine {
                respond(
                    content = jsonError("Upstream denied key $sentValue for this model"),
                    status = HttpStatusCode.BadRequest,
                )
            }
            val client = UpstreamClient(
                totalTimeoutMs = CLIENT_TIMEOUT_MS,
                client = HttpClient(engine),
                pacing = RetryPacing(waiter = Waiter { }),
                clock = ElapsedClock { 0L },
            )
            val ctx = PostContext(
                url = "https://api.example.test/v1/messages",
                auth = auth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiReplies).recording(providerKey),
                observers = PostObservers(wire = WireObserver { attempts += it }),
            )

            val outcome = client.post(ctx, RoundBody.Text("""{"model":"m","messages":[]}""")) {
                StreamRead.Read("done")
            }
            val failed = failedOf(outcome)

            assertFalse(sentValue in failed.cause.said?.text.orEmpty(), "cause.said leaked secret")
            assertFalse(sentValue in failed.evidence.message, "evidence.message leaked secret")
            assertFalse(sentValue in failed.evidence.said.orEmpty(), "evidence.said leaked secret")
            assertFalse(sentValue in failed.evidence.body.orEmpty(), "evidence.body leaked secret")
            assertFalse(sentValue in ProviderErrors.of(providerKey)?.message.orEmpty(), "ProviderErrors leaked secret")
            val recordedError = attempts.single().response.errorText
            assertNotNull(recordedError)
            assertFalse(sentValue in recordedError.orEmpty(), "wire observer errorText leaked secret: $recordedError")
        }

    private fun failedOf(outcome: UpstreamPost<String>): UpstreamFailed = when (outcome) {
        is UpstreamPost.Refused -> outcome.failure
        is UpstreamPost.Ended -> outcome.ending as? UpstreamFailed ?: error("expected UpstreamFailed: $outcome")
        is UpstreamPost.Delivered, UpstreamPost.TurnWaitExhausted -> error("expected failed post, got $outcome")
    }
}

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_INTERNAL_ERROR = 500
private const val HTTP_BAD_GATEWAY = 502
private const val BOUNDARY_WORDS = 30
private const val CLIENT_TIMEOUT_MS = 5_000L
