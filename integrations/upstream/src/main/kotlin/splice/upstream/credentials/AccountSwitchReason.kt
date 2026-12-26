// NEW: Pool-produced switch reasons, split out of AccountPool.kt: the wording the pool stamps on an account switch.
package splice.upstream.credentials

import splice.core.failure.OwnerStep

/** Pool-produced switch reasons, including named provider windows and legacy persisted wording. */
public object AccountSwitchReason {
    internal const val PINNED = "operator pinned this account"
    internal const val ORDERED = "operator account order"
    internal const val PRIMARY_RESET = "primary account reset"
    internal const val RESET_SOONER = "quota resets sooner"
    internal const val PROVIDER_LIMIT = "provider rate limit reached"

    /** What builds before Dec 24, 2026 said for [PROVIDER_LIMIT]; a switch they saved still reads. */
    internal const val WAIT_BUDGET = "rate limit exceeds turn wait budget"
    internal const val FIVE_HOUR_QUOTA = "5-hour quota exhausted"
    internal const val SEVEN_DAY_QUOTA = "7-day quota exhausted"
    internal const val USAGE_READING_FULL = "quota usage reading full"
    internal const val ACCOUNT_UNAVAILABLE_REASON = "account unavailable"
    internal const val SIGN_IN_NEEDED = "previous login needs sign-in"

    /** An expired token its own command renews: the switch is right, and nobody needs to sign in. */
    internal const val TOKEN_EXPIRED = "previous login's token expired"

    /** The session's own client signed in to another account, and the session follows it. */
    internal const val CALLER_LOGIN = "session signed in to this account"

    /** The provider refused the account itself until its owner accepts its updated terms, which no sign-in changes. */
    internal const val TERMS_NOT_ACCEPTED = "previous login's owner must accept the provider's updated terms"

    /** The provider refused the account until its organization allows subscription access, which no sign-in changes. */
    internal const val SUBSCRIPTION_ACCESS_OFF = "previous login's organization does not allow subscription access"

    /** The provider refused the account until its owner changes its plan, which no sign-in or wait changes. */
    internal const val PLAN_HAS_NO_ACCESS = "previous login's plan has no access"

    internal const val BALANCE_SPENT = "previous login has insufficient balance"

    private val reasons = setOf(
        BALANCE_SPENT,
        CALLER_LOGIN,
        PINNED,
        ORDERED,
        PRIMARY_RESET,
        RESET_SOONER,
        PROVIDER_LIMIT,
        WAIT_BUDGET,
        FIVE_HOUR_QUOTA,
        SEVEN_DAY_QUOTA,
        USAGE_READING_FULL,
        ACCOUNT_UNAVAILABLE_REASON,
        SIGN_IN_NEEDED,
        TOKEN_EXPIRED,
        TERMS_NOT_ACCEPTED,
        SUBSCRIPTION_ACCESS_OFF,
        PLAN_HAS_NO_ACCESS,
        planLimit("5-hour"),
        planLimit("7-day"),
        "7d window exhausted",
    )
    private val planWindow = Regex("7-day [A-Za-z0-9][A-Za-z0-9 -]{0,63} plan limit reached")

    internal fun planLimit(windowWords: String): String = "$windowWords plan limit reached"

    /** Why a login its provider blocked until its owner acts stopped serving: the step its owner takes. */
    internal fun ownerStep(step: OwnerStep): String = when (step) {
        OwnerStep.ACCEPT_TERMS -> TERMS_NOT_ACCEPTED
        OwnerStep.ALLOW_SUBSCRIPTION_ACCESS -> SUBSCRIPTION_ACCESS_OFF
        OwnerStep.CHANGE_PLAN -> PLAN_HAS_NO_ACCESS
        OwnerStep.ADD_CREDIT -> BALANCE_SPENT
    }

    /** Why a login moved from [previous] to [chosen]. What stopped the previous login is named before any order, a
     *  full reading included. The 47 moves the Oct 19 journal read as the operator's [ordered] list left a login with
     *  room: token refreshes read as a new caller login (AccountPool's CallerLogin names a real one now). Which limit
     *  stopped it is [AccountAvailability.limitReason], so this stays under the complexity ceiling as limits are
     *  added. */
    internal fun of(previous: PoolAccount?, chosen: PoolAccount, at: Long, policy: Policy): String =
        when {
            previous == null -> ACCOUNT_UNAVAILABLE_REASON
            chosen.label == policy.pinLabel -> PINNED
            !AccountAvailability.available(previous, at, policy.model) ->
                AccountAvailability.limitReason(previous, at, policy.model)
            AccountAvailability.fullReading(previous, at) -> USAGE_READING_FULL
            chosen.label in policy.ordered -> ORDERED
            chosen.primary -> PRIMARY_RESET
            else -> RESET_SOONER
        }

    /** What the pool decides a move by besides the logins: the label pinned on the session or head, the person's
     *  saved order, and the model the turn asks for, which a login's week of one model refuses alone (Nov 3, 2026). */
    internal data class Policy(val pinLabel: String?, val ordered: List<String>, val model: String? = null)

    /** Foreign prose and terminal controls never become printable switch reasons. */
    public fun isSafe(reason: String): Boolean = reason in reasons || planWindow.matches(reason)
}
