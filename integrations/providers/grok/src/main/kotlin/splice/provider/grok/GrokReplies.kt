// NEW: failure-handling slice 3 (2026-10-26). Moved from GrokRefusals, which rode on the login provider: what xAI says
// differently from its API type's standard, which claude-grok's Replies reads before the standard does, on Chat
// Completions and on Responses alike (final-design.md section 12).
//
// Deleted with GrokRefusals, each now the standard's reading: the invalid_image rule (a 400 is Rejected and given up
// on), and xAI's spending-limit reading (xAI answers it with a standard 402, code personal-team-blocked:spending-limit,
// which the standard reads as NeedsPayment: 446 claude-grok journal lines since Oct 19). GrokForbidden keeps the
// freshness rule that decides whether this 403 renews the login.
package splice.provider.grok

import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.OwnerStep
import splice.core.wire.HttpStatus
import splice.upstream.failure.ErrorMessage
import splice.upstream.failure.FailedReply
import splice.upstream.failure.ProviderDeviation

/**
 * xAI reports an expired or revoked OAuth token as 403 `unauthenticated:bad-credentials`, never 401 (the grok-dead-head
 * incident of 2026-07-18: the refresh never fired, and the head answered 403 to every turn until a manual sign-in), and
 * its string `error` form says the OAuth2 access token could not be validated. That 403 is a dead credential: it renews
 * the login once, as a 401 does, unless GrokForbidden finds the token demonstrably fresh, and a renewed login xAI still
 * refuses ends as a rejected login in xAI's words. A plan or billing 403 says none of these words and stays Forbidden.
 *
 * A 429 that states the team's limit as 0 ("Requests per Minute (actual/limit): 0/0") is no burst: the team may send
 * nothing at all. On Dec 17, 2026 eight turns spent two minutes each re-sending into it for zero tokens while the
 * account read as available. It reads as Forbidden with a CHANGE_PLAN block, so the turn ends at once with xAI's words
 * and the login shows as unavailable until a turn is served on it.
 */
public object GrokReplies : ProviderDeviation {
    override fun http(reply: FailedReply): FailureCause.Provider? = when {
        deadCredential(reply) -> FailureCause.Provider.AuthRejected(reply.owner, ErrorMessage.said(reply.body))
        reply.status == HttpStatus.TOO_MANY_REQUESTS && ZERO_LIMIT.containsMatchIn(reply.body) ->
            FailureCause.Provider.Forbidden(
                ErrorMessage.said(reply.body),
                AccountBlock(OwnerStep.CHANGE_PLAN, XAI_CONSOLE),
            )
        else -> null
    }

    override fun deadCredential(reply: FailedReply): Boolean =
        reply.status == HttpStatus.FORBIDDEN && DEAD_TOKEN_WORDS.containsMatchIn(reply.body)
}

/** A limit xAI states as zero: `(actual/limit): N/0`, the team granted no requests at all. */
private val ZERO_LIMIT = Regex("""\(actual/limit\):\s*\d+/0(?!\d)""")

/** Where an xAI team's plan and spending tier are changed. */
private const val XAI_CONSOLE = "console.x.ai"

/** xAI's words for a token it no longer accepts. */
private val DEAD_TOKEN_WORDS = Regex(
    "unauthenticated|bad-credentials|token (is )?(invalid|expired)|(access|oauth2?) token could not be validated",
    RegexOption.IGNORE_CASE,
)
