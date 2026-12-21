// NEW: failure-handling slice 1 (2026-10-26). The facts a provider leaf of FailureCause carries.
package splice.core.failure

/**
 * Who answered no. [MONITOR] is a provider's safety monitor, which stops the conversation and not the one request: it
 * reviews what the model reasoned and did, and once it has flagged a conversation every later message in it meets the
 * same stop. Sending again never clears it, so its line sends the person to a new session. [CLIENT_APP] is a provider
 * that serves a subscription login only to its own client app and refused this request as not coming from it: no
 * re-send and no other login of that kind changes it, and the login stays open to the app it serves.
 */
public enum class RefusedBy { MODEL, POLICY, FILTER, MONITOR, CLIENT_APP }

public enum class LimitWindow { FIVE_HOUR, WEEKLY, MODEL_WEEKLY, BILLING_CYCLE, OTHER }

public enum class ServerFault { INTERNAL, BAD_GATEWAY, GATEWAY_TIMEOUT, FOREIGN_KEY }

public enum class LoginOwner { CLIENT, SPLICE }

/** What an account's owner does before its provider serves the account again. */
public enum class OwnerStep {
    /** Accept the provider's updated terms. */
    ACCEPT_TERMS,

    /** Have the account's organization allow its subscription to be used from a coding client. */
    ALLOW_SUBSCRIPTION_ACCESS,

    /** Change the account's plan: the plan it holds grants no access to the provider's service (Kimi Code on a plan
     *  without it, an xAI team whose rate limit is 0). No sign-in and no wait changes it. */
    CHANGE_PLAN,

    /** The account has no balance; waiting for a rate window cannot fund it. */
    ADD_CREDIT,
}

/**
 * The provider refuses an account itself, not the request: every request on any login of that account meets the same
 * answer until the account's owner takes [step], where the provider says to take it ([where], a place its owner
 * knows, such as claude.ai). Only a provider's own reader names one, from the provider's own words (a vendor fact).
 * [login] is the login that met it as a person knows it, once the turn names it; null where the head holds one login
 * and the line names the head's account.
 */
public data class AccountBlock(val step: OwnerStep, val where: String, val login: String? = null)

/**
 * A model that answered with nothing but empty reasoning, round after round: [items] completed reasoning items in a row
 * carried no summary text and no reasoning, with no text and no tool call between them, over [forMs]. splice's head
 * ends the turn on it (EmptyReasoningRun) instead of letting the provider stream it for hours (2026-11-08: one claudex
 * turn ran 6.3 hours this way).
 */
public data class ReasoningLoop(val items: Int, val forMs: Long)
