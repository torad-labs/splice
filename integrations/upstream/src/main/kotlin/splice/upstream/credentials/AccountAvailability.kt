// NEW: Pure per-account availability and quota math, split out of AccountPool.kt: it takes a PoolAccount and the time and touches no pool state.
// Also the owner-block reads of a pool (OwnerBlocks, failure-handling slice 4).
package splice.upstream.credentials

import splice.core.failure.AccountBlock
import splice.core.usage.QuotaWindow
import splice.upstream.retry.MAX_RATE_LIMIT_COOLDOWN_MS
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// why: a quota window reports usedPercent on a 0-100 scale, so 100.0 is an exhausted window.
private const val FULLY_USED = 100.0

/** The longest a warm session waits, in all, out rate limits on its own login before it moves (Oct 19:
 *  switching mid-session while the cache is hot can cost a lot). A move rebuilds the conversation's whole cache on
 *  the next login, which costs far more than two minutes of waiting. A plan limit or a needed sign-in moves it at once.
 *
 *  It IS the ceiling every rate-limit hold is clamped to ([MAX_RATE_LIMIT_COOLDOWN_MS]), by reference and not by an
 *  equal number: a warm session can wait out any such hold, so a hold alone never disqualifies a stay. Lowering this
 *  below that ceiling would make a long hold move the session, and [Warm.stays] would then need that check back. */
internal const val WARM_LOGIN_WAIT_MS: Long = MAX_RATE_LIMIT_COOLDOWN_MS

/** Pure per-account availability/quota math — every function here takes the [PoolAccount] (and
 *  [at]) it needs and touches no [AccountPool] state, so V4-132 split it out rather than push
 *  [AccountPool] past detekt's 15-function class ceiling (TooManyFunctions) with its new
 *  pin/unpin/pinned/nextTargetLabel surface. Behaviour is byte-identical to the methods it
 *  replaces — a relocation, not a rewrite. */
internal object AccountAvailability {
    /** Free to serve a turn of [model]: selectable, and not held on a plan window the provider named spent, the whole
     *  login's or that model's week (Nov 3, 2026: a login refused Fable for the week still serves Opus). Failover
     *  within one provider (Oct 3): a held login stays held until the reset it named, so the next turn
     *  of the same command goes to the next login, and a restart restores the hold with the rest of the provider's
     *  word. A null [model] reads the whole login's windows alone: the login serves some model. */
    fun available(account: PoolAccount, at: Long, model: String? = null): Boolean =
        account.credentialStatus(at).selectable && !heldForSelection(account, model)

    /** The logins held on their plan for a turn of [model] that could otherwise serve, nearest reset first; ties keep
     *  [order]. */
    fun nearestHeld(order: List<PoolAccount>, at: Long, model: String? = null): List<PoolAccount> =
        order.filter { account ->
            account.credentialStatus(at).selectable &&
                (heldForSelection(account, model) || account.cooldown.providerUnavailableForMs() > 0L)
        }.sortedBy { blockedUntil(it, at, model) ?: Long.MAX_VALUE }

    /** Held only by the provider's short rate limit, its plan named spent by neither a hold nor a full reading: admission
     *  waits that hold out on the same login (CredentialHoldAdmission), so it is no exhausted login. A pool flipped from
     *  such a login to one held on its seven-day window until the next day, and failed turns as every login exhausted
     *  while the first had plan room (claude-splice, Oct 13). */
    fun planRoom(account: PoolAccount, at: Long, model: String? = null): Boolean =
        !account.quotaHeld && account.cooldown.planHold.live(model) == null && !fullReading(account, at)

    private fun heldForSelection(account: PoolAccount, model: String?): Boolean =
        account.cooldown.unavailableForMs() > 0L || account.quotaHeld ||
            account.cooldown.planHold.live(model) != null ||
            (account.cooldown.rateLimitReply != null && account.cooldown.remainingMs() > 0L)

    /** The login a turn takes from [order], then the one it moves to when that one runs out: the first free login, or
     *  when every one is held, the one whose hold ends soonest. At most two; empty when none could serve. A warm
     *  session's [stay] comes first, as it does when the turn is selected ([Warm.stays]). */
    fun upNext(
        order: List<PoolAccount>,
        at: Long,
        stay: PoolAccount? = null,
        model: String? = null,
    ): List<PoolAccount> {
        val pick = { from: List<PoolAccount> ->
            preferredFree(from, at, model).firstOrNull() ?: nearestHeld(from, at, model).firstOrNull()
        }
        val next = stay ?: pick(order) ?: return emptyList()
        return listOfNotNull(next, pick(order.filterNot { it.label == next.label }))
    }

    /** Full readings guide spending, never synthesize a refusal that the provider did not make. */
    fun preferredFree(order: List<PoolAccount>, at: Long, model: String? = null): List<PoolAccount> {
        val free = order.filter { available(it, at, model) }
        return free.filterNot { fullReading(it, at) }.ifEmpty { free }
    }

    fun fullReading(account: PoolAccount, at: Long): Boolean = account.quotaSnapshot?.let {
        exhausted(it.fiveHour, at) || exhausted(it.sevenDay, at)
    } == true

    /** Why [account] stopped serving: its credential first, then the plan the provider named spent. A rejected or
     *  signed-out login needs the person; an expired token its own command renews says only that it expired, never
     *  that a sign-in is needed (the field audit, Oct 13: 3,743 such lines after one token expired). */
    fun limitReason(account: PoolAccount, at: Long, model: String? = null): String {
        val plan = account.cooldown.planHold.live(model)
        val credential = credentialReason(account.credentialStatus(at))
        return when {
            credential != null -> credential
            plan != null -> AccountSwitchReason.planLimit(plan.windowWords)
            account.cooldown.rateLimitReply != null && account.cooldown.remainingMs() > 0L ->
                AccountSwitchReason.PROVIDER_LIMIT
            account.cooldown.unavailableForMs() > 0L -> AccountSwitchReason.WAIT_BUDGET
            else -> AccountSwitchReason.ACCOUNT_UNAVAILABLE_REASON
        }
    }

    /** The credential's half of [limitReason], or null when the credential can send. A login its provider blocked
     *  until its owner acts names the step, which no sign-in takes. */
    private fun credentialReason(credential: Status): String? = when {
        credential.block != null -> AccountSwitchReason.ownerStep(credential.block.step)
        credential.excludedUntilEpochMillis != null -> AccountSwitchReason.SIGN_IN_NEEDED
        credential.renewable -> AccountSwitchReason.TOKEN_EXPIRED
        !credential.credentialPresent -> AccountSwitchReason.SIGN_IN_NEEDED
        else -> null
    }

    fun resetOrder(at: Long, model: String? = null): Comparator<PoolAccount> =
        compareBy<PoolAccount> { account ->
            val quota = account.quotaSnapshot
            rankingWindow(account, quota?.sevenDay, at, model) == null &&
                rankingWindow(account, quota?.fiveHour, at, model) == null
        }.thenBy { !available(it, at, model) }
            .thenBy { rankingWindow(it, it.quotaSnapshot?.sevenDay, at, model)?.resetsAt ?: Long.MAX_VALUE }
            .thenBy { rankingWindow(it, it.quotaSnapshot?.fiveHour, at, model)?.resetsAt ?: Long.MAX_VALUE }
            .thenByDescending { it.primary }
            .thenBy { it.label }

    private fun rankingWindow(account: PoolAccount, window: QuotaWindow?, at: Long, model: String?): QuotaWindow? =
        window?.takeIf {
            val reset = it.resetsAt
            available(account, at, model) && (reset == null || reset > TimeUnit.MILLISECONDS.toSeconds(at))
        }

    fun exhausted(window: QuotaWindow?, at: Long): Boolean {
        if (window == null || window.usedPercent < FULLY_USED) return false
        val reset = window.resetsAt ?: return false
        return TimeUnit.SECONDS.toMillis(reset) > at
    }

    /** Whether a session stays on its login rather than move: it was served there within [WARM_CACHE_MS], and the login
     *  only needs a short wait before it serves again. */
    object Warm {
        /** Claude Code's subscriber requests ask for a one-hour prompt cache, so a session served within the hour may
         *  still hold one there; past it, a move costs no cache. */
        private const val WARM_CACHE_MS = 3_600_000L

        fun recent(servedAt: Long?, at: Long): Boolean = servedAt != null && at - servedAt in 0 until WARM_CACHE_MS

        /** [account] when the session keeps it: served within the hour, no pin or changed caller login elsewhere in
         *  [preference], and the login serves again once a short wait ends (signed in and with plan room). A rate-limit
         *  hold needs no check of its own: it is clamped to [WARM_LOGIN_WAIT_MS] by construction, so the wait always
         *  fits. The reset a 429 body names is left out: it is often the window's reset stamped on a burst limit that
         *  clears in seconds (RateLimitCooldown, V4-61). */
        fun stays(
            account: PoolAccount,
            servedAt: Long?,
            preference: List<PoolAccount>,
            at: Long,
            model: String? = null,
        ): PoolAccount? {
            val signedIn = account.credentialStatus(at).selectable && account.cooldown.unavailableForMs() <= 0L
            val chosen = preference.all { it.label == account.label }
            return account.takeIf { recent(servedAt, at) && chosen && signedIn && planRoom(account, at, model) }
        }
    }

    fun earliestReset(accounts: List<PoolAccount>, at: Long, model: String? = null): Long? =
        accounts.mapNotNull { blockedUntil(it, at, model) }.minOrNull()

    /** When [account] serves a turn of [model] again, or null when nothing holds it: the whole login's holds, and
     *  that model's week where one is held. A null [model] reads the whole login alone. */
    fun blockedUntil(account: PoolAccount, at: Long, model: String? = null): Long? {
        val credential = account.credentialStatus(at)
        if (!credential.credentialPresent) return null
        val snapshot = account.quotaSnapshot
        val blocked = listOfNotNull(snapshot?.fiveHour, snapshot?.sevenDay).filter { exhausted(it, at) }
        val quotaReset = blocked.takeIf { account.quotaHeld }?.mapNotNull(QuotaWindow::resetsAt)?.maxOrNull()
        // Rank by when selection opens, including local backoff that never became a stored provider reset.
        val cooldown = account.cooldown
        val shortHold = cooldown.remainingMs().takeIf { cooldown.rateLimitReply != null } ?: 0L
        val remaining = maxOf(cooldown.providerBackoffMs, cooldown.unavailableForMs(), shortHold)
        // The pool sampled its wall clock before reading elapsed time. Rebuilding a plan reset
        // from the remaining delay can lose a second between those reads.
        val planReset = cooldown.planHold.live()?.resetEpochSeconds
        // Vendors stamp a reset in epoch seconds while the pool's clock runs in milliseconds; a part second rounds up.
        val wholeSeconds = TimeUnit.MILLISECONDS.toSeconds(remaining)
        val extraSecond = if (TimeUnit.SECONDS.toMillis(wholeSeconds) == remaining) 0L else 1L
        val cooldownSeconds = wholeSeconds + extraSecond
        val epochSeconds = TimeUnit.MILLISECONDS.toSeconds(at)
        val cooldownReset = (epochSeconds + cooldownSeconds).takeIf { remaining > 0L }
        val authReset = credential.excludedUntilEpochMillis?.let { millis ->
            val seconds = TimeUnit.MILLISECONDS.toSeconds(millis)
            val rounded = TimeUnit.SECONDS.toMillis(seconds) < millis && seconds < Long.MAX_VALUE
            seconds + if (rounded) 1L else 0L
        }
        val week = model?.let { asked -> account.cooldown.planHold.models().firstOrNull { it.model == asked } }
        return listOfNotNull(quotaReset, planReset, cooldownReset, authReset, week?.resetEpochSeconds)
            .maxOrNull()
    }
}

/**
 * Failure-handling slice 4 (2026-10-27): the logins of a pool that their provider refused until their owner acts
 * (AccountBlock), as selection asks them and names them. Such a login is held from every turn another login can take.
 * Splice can learn that the owner acted only from the provider's next answer, so a turn no other login can take asks a
 * blocked login once more, one turn at a time (its recovery probe), and a turn that finds that ask already running is
 * told the step.
 */
internal object OwnerBlocks {
    /** The logins in [order] such a block stands on at [at]: the last a turn may ask, after every other. One whose
     *  hold has run out is also in the turn's ordinary order, where it is asked first, as its recovery probe. */
    fun lastResort(order: List<PoolAccount>, at: Long): List<PoolAccount> =
        order.filter { it.credentialStatus(at).block != null }

    /** The block a turn no login could take is told, naming the login that met it, or null when none did. */
    fun named(accounts: List<PoolAccount>, at: Long): AccountBlock? =
        accounts.firstNotNullOfOrNull { account -> account.credentialStatus(at).block?.copy(login = account.label) }
}

/** Hears [label]'s holds end on a reading: [ended] names each window that reads reset, a model's id or the login's
 *  own window in words (`7-day`). */
public fun interface EarlyResetHeard {
    public fun heard(label: String, ended: List<String>)
}

/** The pool's word that a login became one a waiting turn may take, and who hears it. Split from AccountPool on
 *  Nov 12, 2026, when a fourth way for that to happen arrived: a usage reading that shows a held window reset before
 *  its time (PlanHold.weigh). */
public class PoolJoins internal constructor(private val onLimit: Runnable? = null) {
    // One pool's books can be served by more than one route (a legacy head and the gateway's runtime for the same
    // provider), and each wakes its own held turns, so each registers here and none replaces another's.
    private val joinedListeners = CopyOnWriteArrayList<Runnable>()
    private val earlyResetListeners = CopyOnWriteArrayList<EarlyResetHeard>()

    /** Hears a login join the pool: the route's held turns may move to it (failure-handling slice 5). */
    public fun whenJoined(listener: Runnable) {
        joinedListeners += listener
    }

    /** Hears a login's hold end on a reading that shows its window reset before its time, before [whenJoined]'s
     *  listeners do. */
    public fun whenEarlyReset(listener: EarlyResetHeard) {
        earlyResetListeners += listener
    }

    private val times = AtomicLong(0L)

    /** How many times a login became one a waiting turn may take: a label the pool did not hold, a label that now
     *  sends another credential (Claude Code signed in to another account in the same place), a login the person
     *  said to ask again, or a login whose reading shows a held window reset before its time. A turn that a login
     *  refused before the newest of these may be offered that login again: what was refused then may be another
     *  account now, or a window that is open again, and a login still spent is kept out by its own hold. */
    public val count: Long get() = times.get()

    private val reset = EarlyResetHeard { label, ended ->
        times.incrementAndGet()
        earlyResetListeners.forEach { it.heard(label, ended) }
        joinedListeners.forEach(Runnable::run)
    }

    /** A login joined, sends another credential under its label, or was asked again. */
    internal fun joined() {
        times.incrementAndGet()
        joinedListeners.forEach(Runnable::run)
    }

    /** Each of [accounts] says here when a reading ends one of its holds. */
    internal fun hears(accounts: List<PoolAccount>) {
        accounts.forEach {
            it.onEarlyReset = reset
            it.cooldown.onAttributedLimit = onLimit
        }
    }
}
