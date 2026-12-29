// NEW: v0.4.0 FEATURES.md §11 — one account chosen once at the turn boundary.
// V4-160 (concentration, 2026-09-18): TtlCredentialIdentitySource moved verbatim to its own file.
// The views status surfaces read (AccountView and the readings inside it) live in AccountViews.kt.
package splice.upstream.credentials

import kotlinx.coroutines.runInterruptible
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.AccountBlock
import splice.core.usage.QuotaSnapshot
import splice.core.util.LocalTimeText
import splice.core.util.WallClock
import splice.upstream.CredentialHeaders
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.retry.SavedLoginHold
import splice.upstream.retry.WarmLoginWait
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** One shared syntax gate for labels at persistence and selection boundaries. */
public object AccountLabelPolicy {
    private val safe = Regex("[a-z0-9][a-z0-9._-]{0,47}")

    public fun isSafe(label: String): Boolean = safe.matches(label)

    /** Native selector ids have their own namespace; credential-folder labels never admit a colon. */
    public fun isSelector(label: String): Boolean =
        isSafe(label) || label.startsWith("native:") && isSafe(label.removePrefix("native:"))
}

/** Reconciles externally replaced credentials without resetting existing session choices or leased turns. */
public fun interface AccountMembershipRefresh {
    public fun refresh()

    /** Re-reads the source now, past any unchanged check [refresh] keeps. */
    public fun reread(): Unit = refresh()
}

/** Binds the refresh source to the pool it updates, once the pool has its initial members. */
public fun interface AccountMembershipFactory {
    public fun create(pool: AccountPool): AccountMembershipRefresh?
}

/** Hears the pins change on their own, so the pins saved between daemon runs change with them: [labels] are the logins
 *  whose pins let go because each read a limit it did not read when it was pinned (none when only a limit cleared), and
 *  [over] is what each login still pinned is pinned over now. */
public fun interface PinsLetGo {
    public fun letGo(labels: Set<String>, over: Map<String, Set<String>>)
}

/** Reads one account's latest provider quota without coupling the SPI to gateway persistence. */
public fun interface AccountQuotaSource {
    public fun snapshot(): QuotaSnapshot?

    /** A provider-proved refusal shared by credentials of the same account, never inferred from a full reading. */
    public val held: Boolean get() = false

    /** Asks to hear each new reading as it arrives, where this source can tell. A login's hold may end on one
     *  (PlanHold.weigh) while every turn waits and none is being selected; a source that cannot tell is read at the
     *  next selection. */
    public fun onRead(listener: Runnable): Unit = Unit
}

// V4-101: AccountNow IS GONE. This module names [splice.core.util.WallClock] directly — the same role
// the alias stood for: a reading of calendar time in epoch milliseconds, used to compare provider
// reset timestamps without a process-global clock in policy code.
//
// V4-122 reconciled the second declaration onto the core one and kept a typealias so every call site
// (SAM conversion included) compiled unchanged. That was the right intermediate and the wrong
// destination: an alias is still a second spelling of one role, and this row exists to leave one
// name. The registry note that marked this pair DELIBERATELY ABSENT was correct, and it is discharged
// by the merge rather than by prose about it.

/** One OAuth identity in a head-local pool. Secrets remain behind [auth]. */
public data class PoolAccount(
    public val label: String,
    public val primary: Boolean,
    public val auth: RefreshableAuthProvider,
    public val quota: AccountQuotaSource,
    public val cooldown: RateLimitCooldown,
    /** Startup presence seed for providers that cannot expose a persisted credential identity. */
    public val credentialPresent: Boolean = true,
    /** Account-specific identity headers, notably Kimi's device identity. */
    public val extraHeaders: CredentialHeaders? = null,
) {
    private data class QuotaObservation(val snapshot: QuotaSnapshot?, val held: Boolean)

    @Volatile
    private var quotaObservation = QuotaObservation(quota.snapshot(), quota.held)
    internal val quotaSnapshot: QuotaSnapshot? get() = quotaObservation.snapshot
    internal val quotaHeld: Boolean get() = quotaObservation.held

    /** One reading of this login is taken, published and weighed at a time ([observeQuota]). Nothing that only reads
     *  [quotaObservation] takes it. */
    private val quotaReading = Any()
    private val identitySource = TtlCredentialIdentitySource(auth as? AccountCredentialIdentitySource)
    private val credentialEligibility =
        AccountCredentialEligibility(identitySource, credentialPresent, cooldown.loginHold)

    /** Hears a hold of this login end because its reading shows the window reset before its time ([PoolJoins]). */
    @Volatile
    internal var onEarlyReset: EarlyResetHeard? = null

    init {
        require(AccountLabelPolicy.isSelector(label)) { "invalid OAuth account label" }
        quota.onRead(Runnable(::observeQuota))
    }

    /** Re-reads credential, quota and proved standing OFF the sticky-session monitor; [AccountPool.select]
     *  calls it for every account before taking the lock, so the in-monitor selection reads only cached facts. */
    internal fun refreshCredentialEvidence() {
        identitySource.refresh()
        observeQuota()
    }

    /** Shares only the raw observation. Quota and standing remain a fresh read for this caller. */
    internal suspend fun refreshCredentialEvidence(loads: AccountEvidenceLoads) {
        loads.refresh(identitySource)
        runInterruptible(loads.ioDispatcher, ::observeQuota)
    }

    /** Reads the login's usage, and ends each plan hold the reading shows reset before its time (PlanHold.weigh). An
     *  admission and a new reading's listener meet here on two threads: a snapshot taken before the other's was
     *  published must not be published, or weighed, after it. The hearers run after the reading, outside the monitor. */
    private fun observeQuota() {
        val ended = synchronized(quotaReading) {
            val snapshot = quota.snapshot()
            quotaObservation = QuotaObservation(snapshot, quota.held)
            snapshot?.let(cooldown.planHold::weigh).orEmpty()
        }
        if (ended.isNotEmpty()) onEarlyReset?.heard(label, ended)
    }

    internal fun acquireCredential(at: Long, now: WallClock): Lease? =
        credentialEligibility.acquire(at, now)

    internal fun credentialStatus(at: Long): Status = credentialEligibility.status(at)

    internal fun markCredentialUnavailable(lease: Lease, block: AccountBlock? = null) {
        credentialEligibility.reject(lease, block)
    }

    internal fun markCredentialMissing(lease: Lease) {
        credentialEligibility.missing(lease)
    }

    internal fun releaseCredentialProbe(lease: Lease) {
        credentialEligibility.release(lease)
    }

    internal fun markTurnSucceeded(lease: Lease): Lease =
        credentialEligibility.succeeded(lease)

    internal fun markCredentialRefreshSucceeded(
        lease: Lease,
    ): Lease {
        identitySource.invalidate()
        identitySource.refresh()
        return credentialEligibility.refreshSucceeded(lease)
    }

    internal fun resetCredentialAvailability() {
        credentialEligibility.reset()
    }

    internal fun askCredentialAgain(at: Long) {
        credentialEligibility.askAgain(at)
    }

    /** Merges an active persisted login hold from an upgrade's secondary route into this live account and store. */
    public fun adoptLoginHold(saved: SavedLoginHold, atEpochMillis: Long) {
        credentialEligibility.adopt(saved, atEpochMillis)
    }
}

/** Why one session moved between accounts. Labels are operator-safe; no provider identity is carried. */
public data class AccountSwitch(
    val from: String,
    val to: String,
    val reason: String,
    val atEpochMillis: Long,
)

/** Immutable choice captured for an entire turn. */
public class AccountSelection internal constructor(
    public val account: PoolAccount,
    public val switch: AccountSwitch? = null,
    lease: Lease,
    /** The head's own switch this choice made, once per change of the login it serves; [switch] is this session's. */
    public val headSwitch: AccountSwitch? = null,
    /** The session stays on the login it was last served on within the hour, so its prompt cache may be warm there:
     *  admission and the retry loop wait a short rate limit out on this login, up to [WARM_LOGIN_WAIT_MS] in all
     *  ([warmWait]), rather than move the turn and rebuild the cache elsewhere. */
    public val warm: Boolean = false,
    /** The session's served clock on this login, stamped when a turn ends cleanly on it ([markTurnSucceeded]). */
    private val served: ServedStamp? = null,
) {
    private val credentialLease = AtomicReference(lease)

    /** This turn's one wait for rate limits on its own login, spent by admission and by every post of the turn;
     *  null for a cold turn, which moves to a free login instead of waiting. */
    public val warmWait: WarmLoginWait? = if (warm) WarmLoginWait(WARM_LOGIN_WAIT_MS) else null

    public val cacheCold: Boolean get() = switch != null

    /** Excludes this account from future selections without changing this turn's immutable choice. [block]: the
     *  provider refused the account itself until its owner acts, which the account's status names until then. */
    public fun markCredentialUnavailable(block: AccountBlock? = null) {
        account.markCredentialUnavailable(credentialLease.get(), block)
    }

    /** Records missing credential evidence, or a failed refresh while the credential file remains. */
    public fun markCredentialMissing() {
        account.markCredentialMissing(credentialLease.get())
    }

    /** Releases recovery-probe ownership when this selection owns it. Idempotent. */
    public fun releaseCredentialProbe() {
        account.releaseCredentialProbe(credentialLease.get())
    }

    /** A clean terminal proves this credential usable, resets its recovery series, and renews the session's warm hour:
     *  this turn served the session on this login, which refreshed its prompt cache there. */
    public fun markTurnSucceeded() {
        credentialLease.set(account.markTurnSucceeded(credentialLease.get()))
        served?.stamp()
    }

    /** A persisted reactive refresh updates this turn's credential revision and resets recovery. */
    public fun markCredentialRefreshSucceeded() {
        credentialLease.set(account.markCredentialRefreshSucceeded(credentialLease.get()))
    }
}

/** One reset timestamp vocabulary for operator responses and turn logs. [format] is the ISO instant a log or journal
 *  line carries; [forPerson] says the same instant the way a person reads it, for the doctor's account text. A turn's
 *  line says its reset through SpliceLines, from the cause. */
public object AccountResetText {
    private val earliestWireInstant = Instant.parse("0000-01-01T00:00:00Z")
    private val latestWireInstant = Instant.parse("9999-12-31T23:59:59Z")

    /** Clamps reset evidence to the four-digit year range shared by prose and IMF-fixdate. */
    public fun normalizedInstant(resetEpochSeconds: Long): Instant =
        Instant.ofEpochSecond(
            resetEpochSeconds.coerceIn(earliestWireInstant.epochSecond, latestWireInstant.epochSecond),
        )

    public fun format(resetEpochSeconds: Long?): String {
        if (resetEpochSeconds == null) return "unknown"
        return normalizedInstant(resetEpochSeconds).toString()
    }

    /** V4-433: [resetEpochSeconds] as "Oct 4, 7:00 PM CDT" in the machine's zone as of this call, or "unknown" when no
     *  reset was named; clamped to the same year range as [format]. [times] names a zone for a test. */
    public fun forPerson(resetEpochSeconds: Long?, times: LocalTimeText = LocalTimeText()): String {
        if (resetEpochSeconds == null) return "unknown"
        return times.at(normalizedInstant(resetEpochSeconds).epochSecond)
    }
}
