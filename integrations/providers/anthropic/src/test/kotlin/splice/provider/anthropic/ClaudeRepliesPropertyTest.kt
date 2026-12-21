// NEW: failure-handling slice 4 (2026-10-27). Anthropic's answer that a Claude account must accept updated terms is a
// block on the account, held over generated replies: whatever status or type carries it, it names the step and where
// the owner takes it. So is its answer that a login's organization does not allow it (2026-11-10). Every other reply
// a Claude login meets is the Messages standard's, so the deviation claims none.
package splice.provider.anthropic

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.LoginOwner
import splice.core.failure.OwnerStep
import splice.core.failure.ProviderWordsFilter
import splice.core.failure.RefusedBy
import splice.core.usage.FIVE_HOUR_CLAIM
import splice.upstream.failure.FailedEvent
import splice.upstream.failure.FailedReply
import splice.upstream.failure.SentKey
import java.time.Instant
import kotlin.random.Random

private const val RUNS = 2_000

/** Anthropic's answer to claude-splice on Oct 27, 2026, verbatim (daemon.log). */
private const val UPDATED_TERMS =
    "We've updated our Consumer Terms and Privacy Policy. You'll need to accept them in claude.ai with the email " +
        "in /status to continue."

/** Where the owner of a Claude account accepts Anthropic's terms. */
private const val CLAUDE_AI = "claude.ai"

/** Sentences a Claude login meets that say nothing about the account's standing. */
private val PLAIN = listOf(
    "messages.0.content: Input should be a valid list",
    "prompt is too long: 212345 tokens > 200000 maximum",
    "Your credit balance is too low to access the Anthropic API.",
    "This request would exceed your account's rate limit. Please try again later.",
    "OAuth token has expired. Please obtain a new token or refresh your existing token.",
    "Overloaded",
    "Internal server error",
    "Updated terms of service apply to API keys created after March 1.",
)

private val STATUSES = listOf(400, 401, 403, 404, 413, 429, 500, 529)
private val TYPES = listOf(
    "invalid_request_error",
    "authentication_error",
    "permission_error",
    "rate_limit_error",
    "api_error",
    "overloaded_error",
)

private val NEVER_SENT = SentKey { _, _ -> false }

/** The block the updated-terms answer puts on the account it was sent to. */
private val ACCEPT_TERMS = AccountBlock(OwnerStep.ACCEPT_TERMS, CLAUDE_AI)

/** Anthropic's answer to every request on one of claude-splice's logins on Nov 10, 2026, verbatim (the journal). */
private const val ORGANIZATION_REFUSES = "OAuth authentication is currently not allowed for this organization."

/** The block that answer puts on the account, and where an admin of its organization lifts it. */
private val ALLOW_ACCESS = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "the organization's settings")

private fun body(type: String, message: String) = buildJsonObject {
    put("type", "error")
    putJsonObject("error") {
        put("type", type)
        put("message", message)
    }
}

private fun reply(status: Int, type: String, message: String, owner: LoginOwner, at: Instant): FailedReply =
    FailedReply(status, emptyMap(), body(type, message).toString(), owner, NEVER_SENT, at)

private fun answeredAt(random: Random): Instant = Instant.ofEpochSecond(1_793_000_000L + random.nextLong(10_000_000))

class ClaudeRepliesPropertyTest {
    @Test
    fun `the updated-terms answer blocks the account until its owner accepts the terms, at any status`() {
        val random = Random(4101)
        repeat(RUNS) {
            val owner = LoginOwner.entries.random(random)
            val reply = reply(STATUSES.random(random), TYPES.random(random), UPDATED_TERMS, owner, answeredAt(random))

            assertEquals(
                FailureCause.Provider.Forbidden(ProviderWordsFilter.of(UPDATED_TERMS), ACCEPT_TERMS),
                ClaudeReplies.http(reply),
                reply.toString(),
            )
            // An account its owner must act on is no dead credential: renewing the login meets the same answer.
            assertFalse(ClaudeReplies.deadCredential(reply), reply.toString())
        }
    }

    @Test
    fun `the same answer in band blocks the account the same way`() {
        val random = Random(4102)
        repeat(RUNS) {
            val owner = LoginOwner.entries.random(random)
            val event = FailedEvent("error", body(TYPES.random(random), UPDATED_TERMS), owner)

            assertEquals(
                FailureCause.Provider.Forbidden(ProviderWordsFilter.of(UPDATED_TERMS), ACCEPT_TERMS),
                ClaudeReplies.event(event),
                event.toString(),
            )
        }
    }

    @Test
    fun `an organization that does not allow a login blocks the account, over HTTP and in band, at any status`() {
        val random = Random(4104)
        val blocked = FailureCause.Provider.Forbidden(ProviderWordsFilter.of(ORGANIZATION_REFUSES), ALLOW_ACCESS)
        repeat(RUNS) {
            val owner = LoginOwner.entries.random(random)
            val type = TYPES.random(random)
            val reply = reply(STATUSES.random(random), type, ORGANIZATION_REFUSES, owner, answeredAt(random))

            assertEquals(blocked, ClaudeReplies.http(reply), reply.toString())
            // Renewing the login meets the same answer, so it is no dead credential either.
            assertFalse(ClaudeReplies.deadCredential(reply), reply.toString())
            assertEquals(blocked, ClaudeReplies.event(FailedEvent("error", body(type, ORGANIZATION_REFUSES), owner)))
        }
    }

    @Test
    fun `every reply that names neither answer is left to the Messages standard`() {
        val random = Random(4103)
        repeat(RUNS) {
            val said = PLAIN.random(random)
            val owner = LoginOwner.entries.random(random)
            val reply = reply(STATUSES.random(random), TYPES.random(random), said, owner, answeredAt(random))

            assertNull(ClaudeReplies.http(reply), reply.toString())
            assertFalse(ClaudeReplies.deadCredential(reply), reply.toString())
            assertNull(ClaudeReplies.planLimit(reply), reply.toString())
            assertNull(ClaudeReplies.event(FailedEvent("error", body(TYPES.random(random), said), owner)), said)
        }
    }
}

/** The bare 429 of Dec 20, 2026, with whatever headers the answer carried. */
private fun bareRefusal(headers: Map<String, String>, owner: LoginOwner): FailedReply =
    FailedReply(429, headers, body("rate_limit_error", "Error").toString(), owner, NEVER_SENT, Instant.EPOCH)

class ClaudeBareRefusalTest {
    @Test
    fun `a bare 429 with no wait and no window is read as a refusal of this request`() {
        val cause = ClaudeReplies.http(bareRefusal(emptyMap(), LoginOwner.SPLICE))

        assertEquals(RefusedBy.CLIENT_APP, (cause as? FailureCause.Provider.Refused)?.by, "cause: $cause")
    }

    @Test
    fun `a bare 429 that names a wait is left to the standard reader`() {
        val cause = ClaudeReplies.http(bareRefusal(mapOf("Retry-After" to "30"), LoginOwner.SPLICE))

        assertNull(cause, "a wait is a limit, not a refusal")
    }

    @Test
    fun `a bare 429 that carries a spent plan window is left to the standard reader`() {
        val headers = mapOf(
            "anthropic-ratelimit-unified-status" to "rejected",
            "anthropic-ratelimit-unified-representative-claim" to FIVE_HOUR_CLAIM,
        )

        val cause = ClaudeReplies.http(bareRefusal(headers, LoginOwner.SPLICE))

        assertNull(cause, "a spent window is that limit, not a refusal")
    }

    /** A spend bucket and a claim this build does not know yet are the provider's own limiter speaking: reading
     *  either as a refusal would end the turn where another login of the same head would have served it. */
    @Test
    fun `a bare 429 the provider's own limiter rejected is left to the standard reader whatever it claims`() {
        for (claim in listOf("overage", "a_window_this_build_does_not_know", null)) {
            val headers = buildMap {
                put("anthropic-ratelimit-unified-status", "rejected")
                claim?.let { put("anthropic-ratelimit-unified-representative-claim", it) }
            }

            val cause = ClaudeReplies.http(bareRefusal(headers, LoginOwner.SPLICE))

            assertNull(cause, "claim $claim: the limiter refused, so this is a limit, not a refusal")
        }
    }
}
