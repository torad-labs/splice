// NEW: failure-handling slice 4 (2026-10-27). What Anthropic says to a Claude subscription login differently from the
// Messages standard, which the Claude head's Replies reads before the standard does (final-design.md section 12).
package splice.provider.anthropic

import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.OwnerStep
import splice.core.failure.ProviderWords
import splice.core.failure.ProviderWordsFilter
import splice.core.failure.RefusedBy
import splice.core.usage.PlanLimits
import splice.core.wire.HttpStatus
import splice.upstream.failure.ERROR_EVENT
import splice.upstream.failure.ErrorMessage
import splice.upstream.failure.FailedEvent
import splice.upstream.failure.FailedReply
import splice.upstream.failure.ProviderDeviation
import splice.upstream.failure.ReplyFacts

/** Where the owner of a Claude account accepts Anthropic's terms, as Anthropic's answer names it. */
private const val CLAUDE_AI = "claude.ai"

/** Where an organization's admin allows its logins' subscriptions. Anthropic's answer names no place, and Claude Code's
 *  own line for the same answer says only "ask your admin to enable access" (anthropics/claude-code#63886). */
private const val ORGANIZATION_SETTINGS = "the organization's settings"

/** The one client app Anthropic serves a Claude subscription login to. */
private const val CLAUDE_CODE = "Claude Code"

/** All Anthropic says when it refuses a subscription login's request that did not come from Claude Code. */
private const val BARE_ERROR = "Error"

/**
 * Anthropic's deviations for a Claude login: an account its owner, or its organization, must act on.
 *
 * On Oct 27, 2026, Anthropic answered claude-splice with a 400 invalid_request_error reading "We've
 * updated our Consumer Terms and Privacy Policy. You'll need to accept them in claude.ai with the email in /status to
 * continue." (daemon.log). The standard reads a 400 as a request the provider rejected, so splice ended 210 turns in
 * one minute saying the request was rejected as sent. The answer is about the account, not the request: every request
 * on any login of that account meets it until the account's owner accepts the terms in claude.ai, which no re-send or
 * renewal changes. It reads as Forbidden with that block, whatever status or type carries it, so the turn moves to
 * another login, the login that met it is held, and a line names the step and where its owner takes it.
 *
 * On Nov 10, 2026, Anthropic answered every request on one of claude-splice's ten logins with a 403 permission_error
 * reading "OAuth authentication is currently not allowed for this organization." Claude Code reads the same answer as
 * "Your organization has disabled Claude subscription access for Claude Code. Use an Anthropic API key instead, or ask
 * your admin to enable access." The standard reads a 403 as a model the plan leaves out, so the turn moved to another
 * login and nothing held the refused one: it had the most room left, so the pool chose it again for every session that
 * started, 20 of them in the 22 minutes after the start, each answered 403 before it was served elsewhere.
 * It is the same kind of answer as the terms one, about the account and not the request, and it carries its own block.
 *
 * On Dec 20, 2026, Anthropic answered every turn that an API client other than Claude Code sent through the door to
 * claude-haiku-5-5 and claude-sonnet-5-5 with a 429 rate_limit_error whose whole message is "Error", with no
 * Retry-After and no plan-window headers, while Claude Code sessions on the same login were served. The same request
 * with Claude Code's system prompt was served too. The standard read it as a limit, so splice sent each turn four
 * times, held the shared login for 20 s and told the client "anthropic is still limiting requests". It reads as a
 * refusal of this request: no re-send and no other login changes it, and the login stays open. Splice sees only the
 * bare answer, not why Anthropic gave it, so the line says what was answered and when Anthropic is known to answer so.
 * An answer that names a wait (Retry-After) or a spent plan window (the unified rejected claim) is a limit and is left
 * to the standard, whatever its message.
 */
public object ClaudeReplies : ProviderDeviation {
    /** How Anthropic's answer names terms the account's owner has not accepted yet. */
    private val updatedTerms = Regex("""updated our Consumer Terms""", RegexOption.IGNORE_CASE)

    /** How Anthropic's answer names an organization that has turned subscription access off for its logins. */
    private val subscriptionAccessOff =
        Regex("""OAuth authentication is (currently )?not allowed for this organization""", RegexOption.IGNORE_CASE)

    override fun http(reply: FailedReply): FailureCause.Provider? {
        val message = ErrorMessage.of(reply.body)
        if (notClaudeCode(reply, message)) return FailureCause.Provider.Refused(RefusedBy.CLIENT_APP, app = CLAUDE_CODE)
        return blocked(message, ErrorMessage.said(reply.body))
    }

    /** Anthropic's bare refusal of a subscription login's request: a 429 naming no reason, no wait, and nothing from
     *  the provider's own rate limiter — a limiter that says it rejected the request is a limit, whatever it claims. */
    private fun notClaudeCode(reply: FailedReply, message: String?): Boolean =
        reply.status == HttpStatus.TOO_MANY_REQUESTS && message == BARE_ERROR &&
            reply.header(ReplyFacts.RETRY_AFTER_HEADER) == null &&
            !PlanLimits.rejected { reply.header(it) }

    override fun event(event: FailedEvent): FailureCause.Provider? {
        if (event.type != ERROR_EVENT) return null
        val message = ErrorMessage.inObject(event.payload)
        return blocked(message, ProviderWordsFilter.of(message))
    }

    private fun blocked(message: String?, said: ProviderWords?): FailureCause.Provider? = when {
        message == null -> null
        updatedTerms.containsMatchIn(message) ->
            FailureCause.Provider.Forbidden(said, AccountBlock(OwnerStep.ACCEPT_TERMS, CLAUDE_AI))
        subscriptionAccessOff.containsMatchIn(message) -> FailureCause.Provider.Forbidden(
            said,
            AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, ORGANIZATION_SETTINGS),
        )
        else -> null
    }
}
