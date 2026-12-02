// NEW: failure-handling slice 4. One ledger per turn, carried to every post and every round of it (TurnRetry), so a
// budget spent by the HTTP attempt loop is spent for the head's round controller too, and no layer multiplies another's
// tries (final-design.md section 8). RetryEngine reads it; whoever executes a step records it here.
package splice.upstream.retry

import splice.core.failure.FailureCause
import java.time.Instant

/** How a token exchange ended: renewed, refused for good, or failed in a way a later exchange can heal. */
internal enum class Exchange { RENEWED, REFUSED, UNAVAILABLE }

/** The budgets a turn's steps spend, one count each (RetryBudgets). [ROTATION] counts the provider's planned socket
 *  rotations, which a turn continues across on their own count and never on a failure's. */
internal enum class Spend {
    BURST, THROTTLE, OVERLOAD, LOADING, SERVER_RESEND, STREAM_RECOVERY, FRESH_REISSUE, EMPTY, CONTINUE_REASONING, AMEND,
    UNRECOGNIZED, CODE_MODE, FOLD, UNREACHABLE, WARM, ROTATION, NONE,
}

/** Last send on the held login's shared probe schedule, on the wall clock. */
public fun interface LoginProbeClock {
    public fun lastSendMs(login: String): Long?
}

/** What one turn has spent on its failures. Not thread-safe: a turn's posts and rounds run one at a time. */
public class RetryLedger(private val probes: LoginProbeClock? = null) {
    private val spent = IntArray(Spend.entries.size)
    private val waitedMs = LongArray(Spend.entries.size)
    private val exchanges = mutableMapOf<String, Int>()
    private val lastExchange = mutableMapOf<String, Exchange>()
    private val refreshed = mutableSetOf<String>()
    private val logins = linkedSetOf<String>()

    /** Sends made outside holds, the first send included. */
    internal var attempts: Int = 0
        private set

    /** The login the turn's sends go out on now: the credential key the attempt loop names, empty for one login. */
    public var login: String = ""
        private set

    /** The logins this turn was sent on, in order. */
    internal val loginsTried: List<String> get() = logins.toList()

    /** One send left for the provider. A send that ends a hold, its probe or its resume, counts toward no budget:
     *  a hold is bounded by its seven days and its missed resets instead. */
    internal fun sent() {
        if (!holding) attempts += 1
        logins += login
    }

    /** When this turn's first hold began, on the wall clock; null until it holds. */
    public var heldSinceMs: Long? = null
        private set

    /** The reset the turn's last hold waited for, or null where it stated none. */
    internal var heldUntil: Instant? = null
        private set

    private var heldFailure: FailureCause? = null

    /** The provider fact behind the current stated hold, retained without turning a probe deadline into a reset. */
    public val heldCause: FailureCause? get() = heldFailure.takeIf { holding && heldUntil != null }

    private var transientSinceMs: Long? = null

    /** Read the login clock at interruption: a peer may have probed since this turn last entered the hold. */
    public val resumeAt: Instant?
        get() {
            if (!holding) return null
            val since = transientSinceMs ?: return heldUntil
            val lastSend = probes?.lastSendMs(login) ?: since
            return Instant.ofEpochMilli(lastSend + ProbeSchedule.firstMs(Probes.RETRY_AFTER))
        }

    /** An accepted response proves the held cause lifted; a later restart must not wake the old reset. */
    public fun served() {
        holding = false
        heldUntil = null
        heldFailure = null
    }

    /** How many logins this turn left on a bare limit (FailureCause.Provider.Limited.isBare) since a send of it was
     *  last accepted. */
    internal var bareMoves: Int = 0
        private set

    private var owedMark: Runnable? = null

    /** The turn left a login on a bare limit, which does not say whose it is. [mark], which marks that login limited,
     *  is owed until the turn's next answer shows it: a send accepted on another login pays it ([accepted]), since the
     *  limit was the first login's own; the same limit on the login the turn moved to drops it ([bareMet]). Until
     *  Nov 17, 2026 the login was marked as the turn left it: one request Anthropic refused on every login that way
     *  was asked of every login of a pool, marked each limited for 20 s and let go of a Use now pin. */
    internal fun leftBare(mark: Runnable) {
        bareMoves += 1
        owedMark = mark
    }

    /** The provider accepted a send of this turn, which shows whose a bare limit before it was: the login's the turn
     *  left on it, which is marked now. */
    internal fun accepted() {
        owedMark?.run()
        owedMark = null
        bareMoves = 0
    }

    /** A bare limit met this turn, on a login the turn [stays] on or leaves. True where it is read on its login now:
     *  the turn's first, on a login the turn stays on. One the turn leaves is owed instead ([leftBare]). The same limit
     *  on the login the turn moved to is neither login's: nothing is read, and what the first was owed is dropped. */
    internal fun bareMet(stays: Boolean): Boolean {
        if (bareMoves == 0) return stays
        owedMark = null
        return false
    }

    /** How many times a stated reset passed without its cause lifting. */
    internal var missedResets: Int = 0
        private set

    /** True from a hold until the turn takes any other step. */
    private var holding = false

    /** Record the advertised deadline and the independent restart wake when this hold begins. */
    internal fun held(step: RetryStep.Hold, nowMs: Long, cause: FailureCause) {
        if (heldSinceMs == null) heldSinceMs = nowMs
        heldUntil = step.until
        transientSinceMs = nowMs.takeIf { step.probes == Probes.RETRY_AFTER }
        heldFailure = cause
        holding = true
    }

    /** Whether the reset the last hold waited for has passed by [now]. */
    private fun resetPassed(now: Instant): Boolean = heldUntil?.let { !now.isBefore(it) } == true

    /** The send that followed a hold met a failure: where the reset the hold waited for has passed by [now], its cause
     *  missed it, counted once per stated reset, before the engine decides whether to hold again. */
    internal fun metAfterHold(now: Instant) {
        if (!holding || !resetPassed(now)) return
        missedResets += 1
        heldUntil = null
    }

    /** The sends go out on [key] from now on. */
    internal fun onLogin(key: String) {
        login = key
    }

    /** [step] was taken for [cause]: its budget is spent once, and its wait counted. */
    public fun took(step: RetryStep, cause: FailureCause) {
        holding = false
        heldUntil = null
        heldFailure = null
        val spend = RetryEngine.spendOf(step, cause, this)
        spent[spend.ordinal] += 1
        if (step is RetryStep.Again) waitedMs[spend.ordinal] += step.afterMs
        if (step is RetryStep.Again && step.how == How.REFRESH_LOGIN) refreshed += login
    }

    /** One token exchange for the current login ended as [outcome]. */
    internal fun exchanged(outcome: Exchange) {
        exchanges[login] = (exchanges[login] ?: 0) + 1
        lastExchange[login] = outcome
    }

    internal fun count(spend: Spend): Int = spent[spend.ordinal]

    internal fun waited(spend: Spend): Long = waitedMs[spend.ordinal]

    /** Token exchanges made for the current login this turn. */
    internal val exchangesForLogin: Int get() = exchanges[login] ?: 0

    /** How the current login's last token exchange ended, or null when none was made. */
    internal val lastExchangeForLogin: Exchange? get() = lastExchange[login]

    /** Whether the current login's renewal already began this turn. */
    internal val refreshStarted: Boolean get() = login in refreshed
}
