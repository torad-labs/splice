// NEW: failure-handling slice 3. xAI's one deviation, held over generated replies: a 403 in xAI's expiry words is a
// dead credential, which renews the login once as a 401 does. Its spending-limit 402 and its refused images are the
// standard's rows now, so the deviation claims neither (final-design.md section 12, D1's second property).
package splice.provider.grok

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.LoginOwner
import splice.core.failure.OwnerStep
import splice.core.failure.ProviderWordsFilter
import splice.upstream.failure.ErrorMessage
import splice.upstream.failure.FailedReply
import splice.upstream.failure.SentKey
import java.time.Instant
import kotlin.random.Random

private const val RUNS = 2_000

/** How xAI spells a token it no longer accepts (the grok-dead-head incident of 2026-07-18), each as a whole body
 *  with the words a line may quote of it: the message of an error object, or an error that is itself a string,
 *  never the JSON around it. */
private val EXPIRED = listOf(
    """{"code":"unauthenticated","msg":"bad-credentials"}""" to null,
    """{"error":"The OAuth2 access token could not be validated"}""" to
        "The OAuth2 access token could not be validated",
    """{"error":{"message":"token is expired","code":"expired_token"}}""" to "token is expired",
    """{"error":{"message":"The access token could not be validated","type":"invalid_request_error"}}""" to
        "The access token could not be validated",
)

/** xAI's other 403s and 402s, which the standard reads: the spending limit of Oct 20 included. */
private val OTHER = listOf(
    """{"code":"personal-team-blocked:spending-limit","error":"Your team has run out of credits"}""",
    """{"error":{"code":"invalid_image","message":"Image dimensions 1x1 are too small."}}""",
    """{"error":{"message":"You need a Grok subscription to use this model","code":"forbidden"}}""",
    """{"error":{"message":"Internal server error","code":"server_error"}}""",
)

/** The 429 of Dec 17, 2026: a team xAI grants no requests at all, which no wait or re-send changes. */
private const val ZERO_LIMIT_429 =
    """{"code":"resource-exhausted","error":"Too many requests for team T and model grok-4.7. """ +
        """Your team's rate limit is — Requests per Minute (actual/limit): 0/0. """ +
        """Your rate limit tier is determined based on your cumulative spend."}"""

/** A real burst: the team sent more than its limit allows, and a wait lets it send again. */
private const val BURST_429 =
    """{"code":"resource-exhausted","error":"Too many requests for team T and model grok-4.7. """ +
        """Your team's rate limit is — Requests per Minute (actual/limit): 481/480."}"""

private val STATUSES = listOf(400, 401, 402, 403, 404, 429, 500, 502, 503)

private val NEVER_SENT = SentKey { _, _ -> false }

private fun reply(status: Int, body: String, owner: LoginOwner, at: Instant): FailedReply =
    FailedReply(status, emptyMap(), body, owner, NEVER_SENT, at)

private fun answeredAt(random: Random): Instant =
    Instant.ofEpochSecond(1_793_000_000L + random.nextLong(10_000_000))

class GrokRepliesPropertyTest {
    @Test
    fun `a 403 in xAI's expiry words is a dead credential, read as the rejected login it is`() {
        val random = Random(341)
        repeat(RUNS) {
            val (body, words) = EXPIRED.random(random)
            val owner = LoginOwner.entries.random(random)
            val reply = reply(403, body, owner, answeredAt(random))

            assertTrue(GrokReplies.deadCredential(reply), body)
            assertEquals(
                FailureCause.Provider.AuthRejected(owner, ProviderWordsFilter.of(words)),
                GrokReplies.http(reply),
                body,
            )
        }
    }

    @Test
    fun `the same expiry words at any other status are left to the standard`() {
        val random = Random(342)
        repeat(RUNS) {
            val (body) = EXPIRED.random(random)
            val status = STATUSES.filter { it != 403 }.random(random)
            val reply = reply(status, body, LoginOwner.entries.random(random), answeredAt(random))

            assertFalse(GrokReplies.deadCredential(reply), "$status $body")
            assertNull(GrokReplies.http(reply), "$status $body")
        }
    }

    @Test
    fun `a 429 that states a zero limit blocks the account until its owner changes the plan`() {
        val owner = LoginOwner.SPLICE
        val reply = reply(429, ZERO_LIMIT_429, owner, Instant.ofEpochSecond(1_797_000_000L))

        assertEquals(
            FailureCause.Provider.Forbidden(
                ErrorMessage.said(ZERO_LIMIT_429),
                AccountBlock(OwnerStep.CHANGE_PLAN, "console.x.ai"),
            ),
            GrokReplies.http(reply),
        )
        assertFalse(GrokReplies.deadCredential(reply))
    }

    @Test
    fun `a 429 over a limit above zero stays the standard's rate limit`() {
        val reply = reply(429, BURST_429, LoginOwner.SPLICE, Instant.ofEpochSecond(1_797_000_000L))

        assertNull(GrokReplies.http(reply))
    }

    @Test
    fun `a spending limit, a refused image and every other answer are the standard's rows`() {
        val random = Random(343)
        repeat(RUNS) {
            val body = OTHER.random(random)
            val reply = reply(STATUSES.random(random), body, LoginOwner.entries.random(random), answeredAt(random))

            assertNull(GrokReplies.http(reply), reply.toString())
            assertFalse(GrokReplies.deadCredential(reply), reply.toString())
            assertNull(GrokReplies.planLimit(reply), reply.toString())
        }
    }
}
