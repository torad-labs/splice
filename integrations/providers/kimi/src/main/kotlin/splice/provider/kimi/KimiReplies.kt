// NEW: failure-handling slice 3 (2026-10-26). Moved from KimiRefusals, which rode on the login provider: what Kimi
// says differently from Anthropic's Messages standard, which claude-kimi's Replies reads before the standard does
// (final-design.md section 12). Everything else Kimi answers reads as every Anthropic head reads it.
package splice.provider.kimi

import kotlinx.serialization.json.JsonObject
import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LimitWindow
import splice.core.failure.OwnerStep
import splice.core.failure.ProviderWords
import splice.core.failure.ProviderWordsFilter
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.upstream.failure.ERROR_EVENT
import splice.upstream.failure.ErrorMessage
import splice.upstream.failure.FailedEvent
import splice.upstream.failure.FailedReply
import splice.upstream.failure.ProviderDeviation
import splice.upstream.failure.ReplyFacts

/**
 * Kimi's plan and usage-limit deviations from the Messages standard.
 *
 * A plan-tier answer (the subscription does not include the model, or caps it at 256k) is Kimi's verdict on the
 * account's plan, whatever status spells it. Kimi sends it as a 401, which the standard reads as a dead login and
 * renews; a renewed login meets the same plan. It reads as Forbidden in Kimi's words, so it spends no refresh and the
 * line says the plan excludes the model (KimiRefusals.kt:8-10 before slice 3).
 *
 * A plan with no Kimi Code at all ("does not have access to Kimi Code right now", a 403 on Dec 17, 2026) refuses every
 * model on the account, not one: it reads as Forbidden with a CHANGE_PLAN block, so the login is held and shows as
 * unavailable until a turn is served on it, instead of reading as open beside every refusal.
 *
 * Kimi's 5-hour limit names its window. The 429 of Oct 23 read "You've reached your 5-hour usage limit.
 * Your quota will reset when the current 5-hour window ends" with no Retry-After (audit-maps.md:1075), and none of 62
 * retried turns recovered (audit-maps.md:1078). It reads as Limited with the FIVE_HOUR window, at the lift the reply
 * states, which is none. Its monthly billing-cycle exhaustion likewise names its window, without inventing a reset.
 */
public object KimiReplies : ProviderDeviation {
    private val oauth = KimiOAuth()

    override fun http(reply: FailedReply): FailureCause.Provider? =
        plan(reply.body, ErrorMessage.said(reply.body)) ?: limit(reply)

    private fun limit(reply: FailedReply): FailureCause.Provider? = when {
        reply.status == HttpStatus.TOO_MANY_REQUESTS && BILLING_CYCLE.containsMatchIn(reply.body) ->
            FailureCause.Provider.Limited(
                ReplyFacts.retryAfterLift(reply) ?: Lift.Unstated,
                LimitWindow.BILLING_CYCLE,
                ErrorMessage.said(reply.body),
            )
        reply.status == HttpStatus.TOO_MANY_REQUESTS && FIVE_HOUR.containsMatchIn(reply.body) ->
            fiveHour(ReplyFacts.retryAfterLift(reply) ?: Lift.Unstated, ErrorMessage.said(reply.body))
        else -> null
    }

    override fun event(event: FailedEvent): FailureCause.Provider? {
        if (event.type != ERROR_EVENT) return null
        val said = ProviderWordsFilter.of(ErrorMessage.inObject(event.payload))
        val sent = event.payload.toString()
        return plan(sent, said) ?: when {
            errorType(event.payload) == RATE_LIMIT_ERROR && BILLING_CYCLE.containsMatchIn(sent) ->
                FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.BILLING_CYCLE, said)
            errorType(event.payload) == RATE_LIMIT_ERROR && FIVE_HOUR.containsMatchIn(sent) ->
                fiveHour(Lift.Unstated, said)
            else -> null
        }
    }

    /** What Kimi says of the plan, whatever status or event carries it: no Kimi Code at all, or one model left out. */
    private fun plan(text: String, said: ProviderWords?): FailureCause.Provider? = when {
        NO_KIMI_CODE.containsMatchIn(text) -> noKimiCode(said)
        oauth.isPlanTierRejection(text) -> FailureCause.Provider.Forbidden(said)
        else -> null
    }

    private fun noKimiCode(said: ProviderWords?): FailureCause.Provider =
        FailureCause.Provider.Forbidden(said, AccountBlock(OwnerStep.CHANGE_PLAN, KIMI_CODE_PLANS))

    private fun fiveHour(lift: Lift, said: ProviderWords?): FailureCause.Provider =
        FailureCause.Provider.Limited(lift, LimitWindow.FIVE_HOUR, said)

    private fun errorType(payload: JsonObject): String? = JsonScalars.str(payload["error"] as? JsonObject, "type")
}

private const val RATE_LIMIT_ERROR = "rate_limit_error"

/** Where Kimi sends a plan without Kimi Code to change it, as its refusal names it. */
private const val KIMI_CODE_PLANS = "kimi.com/code"

/** Kimi's words for a plan that holds no Kimi Code at all, as against one model it leaves out. */
private val NO_KIMI_CODE = Regex("""does not have access to Kimi Code""", RegexOption.IGNORE_CASE)

/** How Kimi names its 5-hour window in a limit's message. */
private val FIVE_HOUR = Regex("""5-hour usage limit""", RegexOption.IGNORE_CASE)

/** Kimi's billing-cycle exhaustion is not a transient burst, even if a generic Retry-After is attached. */
private val BILLING_CYCLE = Regex("""monthly usage limit|billing cycle""", RegexOption.IGNORE_CASE)
