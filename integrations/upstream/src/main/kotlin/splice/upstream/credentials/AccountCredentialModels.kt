// NEW: split from AccountCredentialEligibility — its lease, status and state value types.
package splice.upstream.credentials

import splice.core.failure.AccountBlock
import splice.core.util.WallClock
import splice.storage.auth.CredentialFileIdentity
import splice.upstream.retry.LoginHoldStore
import splice.upstream.retry.SavedLoginHold
import java.util.concurrent.atomic.AtomicReference

internal data class Lease(
    val identity: CredentialFileIdentity?,
    val generation: Long,
    val probeToken: Long?,
    val now: WallClock,
)

internal data class Status(
    val credentialPresent: Boolean,
    val selectable: Boolean,
    val excludedUntilEpochMillis: Long?,
    val reason: String?,
    /** Not present, and its own command renews it (CredentialEvidence.renewable): no sign-in is needed. */
    val renewable: Boolean = false,
    /** The provider refused the account itself until its owner takes this step, which no sign-in changes. It
     *  stands from that refusal until the login serves a turn or its credential names another account: through
     *  the hold, and after the hold's time has run out and the next turn may ask again. Null for every other
     *  hold. Until Nov 11, 2026 it ended with the hold's time: a login read "Use now" on
     *  its card an hour after its refusal, and a session that found its recovery probe running moved off it
     *  with only "account unavailable" for a reason. */
    val block: AccountBlock? = null,
    /** The last sign-in was refused, the hold for it has run out, and nothing has succeeded since: the next turn may
     *  ask this login, and nothing yet says that it will be served. */
    val unproven: Boolean = false,
)

/** The login's state. Its hold is written to [kept] at each change and put back from it at the start, so a
 *  restart does not send the next turns to a login its provider has just refused (Nov 12, 2026). */
internal class CredentialKeptState(evidence: CredentialEvidence, private val kept: LoginHoldStore?) {
    private val now = AtomicReference(evidence.initialState().restored(kept, evidence))

    fun get(): State = now.get()

    fun compareAndSet(current: State, updated: State): Boolean {
        if (!now.compareAndSet(current, updated)) return false
        if (updated.hold != current.hold || updated.failureCount != current.failureCount) keep()
        return true
    }

    /** Writes the hold as it stands at this moment, so of two changes in a row the later one is the one kept. */
    @Synchronized
    private fun keep() {
        kept?.save(now.get().saved())
    }
}

internal class CredentialEvidence(
    private val source: AccountCredentialIdentitySource?,
    private val configuredCredentialPresent: Boolean,
) {
    val tracksIdentity: Boolean get() = source != null

    /** The provider account the credential names now, where its source proves one (credentialAccount). */
    fun account(): String? = source?.credentialAccount()

    fun initialState(): State {
        val observed = observe()
        val present = observed.initialPresence(configuredCredentialPresent)
        return State(observed.identity, present, 0, null, null, 0L, renewable = !present && observed.renewable)
    }

    fun observe(): Observation {
        val observed = source?.credentialEvidence()
        return Observation(
            observed?.identity,
            observed?.presence ?: AccountCredentialIdentitySource.CredentialPresence.UNKNOWN,
            observed?.renewable == true,
        )
    }
}

internal data class Observation(
    val identity: CredentialFileIdentity?,
    val presence: AccountCredentialIdentitySource.CredentialPresence,
    val renewable: Boolean,
) {
    fun initialPresence(configured: Boolean): Boolean = when {
        identity != null -> true
        presence == AccountCredentialIdentitySource.CredentialPresence.PRESENT -> true
        presence == AccountCredentialIdentitySource.CredentialPresence.MISSING -> false
        else -> configured
    }

    fun reconciled(current: State, source: CredentialEvidence): State = when {
        identity != null -> current.observeIdentity(identity, source)
        presence == AccountCredentialIdentitySource.CredentialPresence.PRESENT -> current.observePresent()
        presence == AccountCredentialIdentitySource.CredentialPresence.MISSING ->
            current.observeMissing().copy(renewable = renewable)
        else -> current
    }

    fun refreshed(current: State): State = when (presence) {
        AccountCredentialIdentitySource.CredentialPresence.MISSING ->
            current.observeMissing().copy(renewable = renewable)
        AccountCredentialIdentitySource.CredentialPresence.PRESENT,
        AccountCredentialIdentitySource.CredentialPresence.UNKNOWN,
        -> current.recovered(identity)
    }
}

internal data class State(
    val identity: CredentialFileIdentity?,
    val credentialPresent: Boolean,
    val failureCount: Int,
    val hold: Hold?,
    val probeToken: Long?,
    val generation: Long,
    val renewable: Boolean = false,
) {
    /** A changed credential file is a new credential, which ends a hold, except a hold on the ACCOUNT: the
     *  provider blocked the account, and a rewritten file that still names it is the same blocked login. On Nov 11,
     *  2026, Claude Code rewrote its credential file around the same token one second after its login was held for
     *  its organization's block; the hold ended with the rewrite, and the next session's first request
     *  went to that login 56 seconds after the hold began. [source] is asked for its account only then.
     *  A file that names another account, or none splice can prove, ends the hold. */
    fun observeIdentity(observed: CredentialFileIdentity, source: CredentialEvidence): State = when {
        !credentialPresent -> recovered(observed)
        identity == null -> copy(identity = observed)
        identity == observed -> this
        hold?.blocks(source) == true -> copy(identity = observed)
        else -> recovered(observed)
    }

    fun observePresent(): State = if (credentialPresent) this else recovered(null)

    fun observeMissing(): State = if (!credentialPresent) {
        this
    } else {
        copy(
            identity = null,
            credentialPresent = false,
            failureCount = 0,
            hold = null,
            probeToken = null,
            generation = generation + 1L,
        )
    }

    fun recovered(observed: CredentialFileIdentity?): State = copy(
        identity = observed ?: identity,
        credentialPresent = true,
        renewable = false,
        failureCount = 0,
        hold = null,
        probeToken = null,
        generation = generation + 1L,
    )

    fun resetRuntime(): State = copy(
        failureCount = 0,
        hold = null,
        probeToken = null,
        generation = generation + 1L,
    )

    /** Whether this login was refused, its hold has run out [at], and nothing has succeeded on it since. */
    fun unproven(at: Long): Boolean = hold?.let { it.untilEpochMillis <= at } == true

    /** This login's hold as a restart keeps it; null when nothing holds the login. */
    fun saved(): SavedLoginHold? =
        hold?.let { SavedLoginHold(it.untilEpochMillis, failureCount, it.block, it.account, identity) }

    /** The state a start begins from. What [kept] holds stands again on the credential it was put on: the same
     *  account where the provider blocked the account, the same file otherwise. On any other credential, or on
     *  none, it is dropped: a sign-in while the daemon was down is a new credential, which ends a hold. */
    fun restored(kept: LoginHoldStore?, source: CredentialEvidence): State {
        val saved = kept?.load() ?: return this
        val hold = Hold(saved.untilEpochMillis, saved.block, saved.account)
        val sameFile = saved.identity != null && saved.identity == identity
        if (credentialPresent && hold.isLegacyBlock(saved)) {
            val upgraded = copy(
                failureCount = saved.failureCount,
                hold = Hold(saved.untilEpochMillis, saved.block, source.account()),
            )
            kept.save(upgraded.saved())
            return upgraded
        }
        return if (credentialPresent && hold.standsOn(source, sameFile)) {
            copy(failureCount = saved.failureCount, hold = hold)
        } else {
            kept.save(null)
            this
        }
    }

    fun failed(lease: Lease, block: AccountBlock?, source: CredentialEvidence): State {
        val count = when {
            lease.probeToken != null -> minOf(failureCount + 1, MAX_AUTH_FAILURE_COUNT)
            failureCount == 0 -> 1
            else -> failureCount
        }
        val exponent = (count - 1).coerceIn(0, MAX_AUTH_FAILURE_COUNT - 1)
        val delay = minOf(FIRST_AUTH_HOLD_MS shl exponent, MAX_AUTH_HOLD_MS)
        return copy(
            failureCount = count,
            hold = Hold(lease.now() + delay, block, block?.let { source.account() }),
            probeToken = null,
            generation = generation + 1L,
        )
    }

    /** This state with [saved], a hold another route kept for this login, merged in where it still stands on this
     *  credential, by the rule a restart uses ([Hold.standsOn]). An identity unknown on either side contradicts
     *  nothing here, since both routes name the same live login. */
    fun adopted(saved: SavedLoginHold, source: CredentialEvidence, at: Long): State {
        val active = saved.untilEpochMillis > at || saved.block != null
        if (!credentialPresent || !active) return this
        val sameFile = saved.identity == null || identity == null || saved.identity == identity
        if (!Hold(saved.untilEpochMillis, saved.block, saved.account).standsOn(source, sameFile)) return this
        val merged = mergeHold(saved, source.account())
        val failures = maxOf(failureCount, saved.failureCount)
        return if (hold == merged && failureCount == failures) {
            this
        } else {
            copy(failureCount = failures, hold = merged, probeToken = null, generation = generation + 1L)
        }
    }

    private fun mergeHold(saved: SavedLoginHold, currentAccount: String?): Hold = Hold(
        maxOf(hold?.untilEpochMillis ?: 0L, saved.untilEpochMillis),
        hold?.block ?: saved.block,
        hold?.account ?: saved.account ?: currentAccount,
    )
}

/** A hold on this login after its provider refused it, until [untilEpochMillis]. With [block], the provider refused
 *  the account itself until its owner takes that step, which only a turn served on the login again shows;
 *  [account] is the account the credential named when it was refused, where its source proves one. */
internal data class Hold(val untilEpochMillis: Long, val block: AccountBlock? = null, val account: String? = null) {
    /** Whether this hold is a block on the very account the credential in [source] names now. */
    fun blocks(source: CredentialEvidence): Boolean =
        block != null && account != null && account == source.account()

    /** Whether [saved] is a pre-identity legacy block file (saved before identity/account tracking existed). */
    fun isLegacyBlock(saved: SavedLoginHold): Boolean =
        block != null && listOf(account, saved.identity).all { it == null }

    /** Whether this kept hold still applies on [source]: account-matched for a block, or same file when the
     *  account is not contradicted by another proved account. */
    fun standsOn(source: CredentialEvidence, sameFile: Boolean): Boolean = when {
        block == null -> sameFile
        blocks(source) -> true
        account != null && source.account() != null -> false
        else -> sameFile
    }
}
