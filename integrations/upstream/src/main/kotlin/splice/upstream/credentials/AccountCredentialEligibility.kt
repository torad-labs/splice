// NEW: V4-10 timed authentication holds and one-owner recovery probes per pooled account.
package splice.upstream.credentials

import splice.core.failure.AccountBlock
import splice.core.util.WallClock
import splice.upstream.retry.LoginHoldStore
import splice.upstream.retry.SavedLoginHold

private const val TERMINAL_401 = "terminal_401"
private const val CREDENTIAL_MISSING = "credential_missing"
private const val RECOVERY_PROBE_IN_FLIGHT = "recovery_probe_in_flight"
internal fun interface ProbeTokenSequence {
    fun next(): Long
}

internal const val FIRST_AUTH_HOLD_MS = 300_000L
internal const val MAX_AUTH_HOLD_MS = 3_600_000L
internal const val MAX_AUTH_FAILURE_COUNT = 5

internal class AccountCredentialEligibility(
    identitySource: AccountCredentialIdentitySource?,
    configuredCredentialPresent: Boolean,
    kept: LoginHoldStore? = null,
    /** The recovery-probe token sequence; injectable so tests can pin it instead of process-wide state. */
    private val probeTokens: ProbeTokenSequence = ProbeTokenSequence(
        java.util.concurrent.atomic.AtomicLong()::incrementAndGet,
    ),
) {
    private val evidence = CredentialEvidence(identitySource, configuredCredentialPresent)
    private val state = CredentialKeptState(evidence, kept)

    /** A lease to send on this login, or null while it may not: no credential, a hold, or a probe already in flight.
     *  A login its provider blocked until its owner acts ([AccountBlock]) is held from the turns another login can
     *  take, which never ask it ([status] names it unselectable), yet a turn left with no other login may ask it
     *  through its hold: the provider's answer is the only way splice learns that the owner acted. */
    fun acquire(at: Long, now: WallClock): Lease? {
        while (true) {
            val current = reconcile()
            // A hold with no block shuts the login out until it lapses; a block lets a turn with no other login ask.
            val shutOut = current.hold?.takeIf { it.untilEpochMillis > at && it.block == null } != null
            val excluded = !current.credentialPresent || shutOut
            if (excluded || current.probeToken != null) return null
            val recoveryProbe = current.hold != null
            if (!recoveryProbe) return Lease(current.identity, current.generation, null, now)
            val token = probeTokens.next()
            val updated = current.copy(probeToken = token, generation = current.generation + 1L)
            if (state.compareAndSet(current, updated)) {
                return Lease(updated.identity, updated.generation, token, now)
            }
        }
    }

    fun status(at: Long): Status {
        val current = reconcile()
        val holdActive = current.hold?.let { it.untilEpochMillis > at } == true
        val reason = when {
            !current.credentialPresent -> CREDENTIAL_MISSING
            holdActive -> TERMINAL_401
            current.probeToken != null -> RECOVERY_PROBE_IN_FLIGHT
            else -> null
        }
        return Status(
            credentialPresent = current.credentialPresent,
            selectable = current.credentialPresent && !holdActive && current.probeToken == null,
            excludedUntilEpochMillis = current.hold?.untilEpochMillis.takeIf { holdActive },
            reason = reason,
            renewable = !current.credentialPresent && current.renewable,
            // The block stands past the hold's time: only a served turn or another account's credential ends it.
            block = current.hold?.block,
            unproven = current.unproven(at),
        )
    }

    /** The provider refused this login: held from later turns, and with [block], until its owner acts. */
    fun reject(lease: Lease, block: AccountBlock? = null) {
        scheduleFailure(lease, block)
    }

    fun missing(lease: Lease) {
        if (evidence.tracksIdentity) scheduleFailure(lease) else markLegacyMissing(lease)
    }

    fun release(lease: Lease) {
        val token = lease.probeToken ?: return
        while (true) {
            val current = state.get()
            if (current.probeToken != token) return
            val updated = current.copy(probeToken = null, generation = current.generation + 1L)
            if (state.compareAndSet(current, updated)) return
        }
    }

    fun succeeded(lease: Lease): Lease {
        while (true) {
            val current = reconcile()
            if (current.generation != lease.generation) return lease
            val updated = current.resetRuntime()
            if (state.compareAndSet(current, updated)) {
                return Lease(updated.identity, updated.generation, null, lease.now)
            }
        }
    }

    fun refreshSucceeded(lease: Lease): Lease {
        while (true) {
            val current = state.get()
            if (current.generation != lease.generation) return lease
            val updated = evidence.observe().refreshed(current)
            if (state.compareAndSet(current, updated)) {
                return if (updated.credentialPresent) {
                    Lease(updated.identity, updated.generation, null, lease.now)
                } else {
                    lease
                }
            }
        }
    }

    fun reset() {
        while (true) {
            val current = reconcile()
            if (state.compareAndSet(current, current.resetRuntime())) return
        }
    }

    /** The person asks for this login again ([AccountPool.askAgain]). Its hold ends [at] this moment and its series
     *  of refusals starts over, so the next turn that reaches it asks the provider, and a refusal holds it for the
     *  first, shortest time. A block its provider put on it stays named: splice learns that the owner acted only from
     *  the provider's next answer, so the login reads blocked until a turn is served on it ([succeeded]). On Nov 11,
     *  2026 this let go of the block as well, and a login pressed Try again read as one a turn could take for three
     *  minutes, until Anthropic refused it again. */
    fun askAgain(at: Long) {
        while (true) {
            val current = reconcile()
            val named = current.hold?.takeIf { it.block != null }?.copy(untilEpochMillis = at)
            if (state.compareAndSet(current, current.resetRuntime().copy(hold = named))) return
        }
    }

    /** Merges an active hold migrated from a secondary route into this login's live state and store. */
    fun adopt(saved: SavedLoginHold, at: Long) {
        while (true) {
            val current = reconcile()
            val updated = current.adopted(saved, evidence, at)
            if (updated == current) return
            if (state.compareAndSet(current, updated)) return
        }
    }

    private fun scheduleFailure(lease: Lease, block: AccountBlock? = null) {
        while (true) {
            val current = reconcile()
            if (current.generation != lease.generation) return
            val updated = current.failed(lease, block, evidence)
            if (state.compareAndSet(current, updated)) return
        }
    }

    private fun markLegacyMissing(lease: Lease) {
        while (true) {
            val current = state.get()
            if (current.generation != lease.generation) return
            if (state.compareAndSet(current, current.observeMissing())) return
        }
    }

    private fun reconcile(): State {
        while (true) {
            val current = state.get()
            val updated = evidence.observe().reconciled(current, evidence)
            if (updated == current) return current
            if (state.compareAndSet(current, updated)) return updated
        }
    }
}
