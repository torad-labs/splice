// PORT-OF: splice/spi/UpstreamClient.kt (rateLimitedUntilMs and every one of its touch points) @ 3879c4c — invariants unchanged: NF-01's clamp and escape hatch, and latest-max arming.
//
// The shared 429 horizon (HD-25). Each pooled account owns one; legacy heads use the UpstreamClient's
// instance. A turn that gives up on a 429 marks its login limited here, and the mark only steers
// account selection and names the limit on status. Finite temporary limits still ask the provider on each
// turn (Oct 26). A named exhausted window with no reset, or a billing-cycle limit, refuses promptly with
// its stored cause during this same bounded horizon (Nov 7); expiry permits an explicit new turn to re-probe.
// Before Oct 26 this horizon
// made every later turn on the login sleep or fail fast with a 429 the provider never sent, and on
// claude-splice the ten slowest turns of Oct 25 waited 45 s to 2.3 min on it and then
// failed anyway.
//
// This is SHARED MUTABLE STATE, and that is exactly why every touch point moved together rather
// than the state being split from its rules: the AtomicLong, the arming, the clamp, the doctor read
// and the restart escape hatch are all here, and nothing outside this file names the horizon. The
// arming idiom used to be written TWICE — statusPlan's UP-001 arm and
// rateLimitedPlan's 429 arm each spelled out `clock() + minOf(pushback, MAX)` followed by
// `accumulateAndGet(max)` — and is now [arm], called from both.
//
// NF-01's wall retired to UpstreamClientRateLimitTest and HeadServerCapacityTest: the clamp, and
// clear() dropping an armed horizon through a real restart.
//
// V4-47 (2026-09-16): the provider's own reset is CAPTURED here and NAMED to the operator, but the
// horizon is deliberately NOT extended to it. THAT DECISION IS LOAD-BEARING — do not "simplify" the
// lift away. Two reasons, hardest first.
//  1. Restart is this file's ONLY escape hatch, so what steers selection must live on state clear()
//     can reach. Gate it on a horizon restart cannot clear and you rebuild the permanent poisoning
//     NF-01 exists to prevent, with no operator escape short of killing the daemon. V4-412: the
//     provider's reset and V4-233's plan hold are persisted and survive that call; the horizon is not.
//  2. The bounded lift is what DETECTS THE OPERATOR TOPPING UP. Extending the horizon to the
//     provider reset makes a pool steer away from a restored login for hours.
// Native credential-scoped replies restore a bounded horizon from their live reset instead. Startup
// keeps that horizon; it still expires at the same two-minute ceiling, never at a distant plan reset.
//
// BLOCKED destination, recorded so it is not re-proposed: features/turns/.../usage/RateLimitStore.kt
// is in :features-turns, and :upstream depends only on :core — that edge would invert.
package splice.upstream.retry

import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.usage.PlanLimit
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.core.wire.NativeReply
import splice.upstream.RetryNotice
import splice.upstream.StreamStart
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * [clock] is the SAME instance UpstreamClient was constructed with, never a second one: the horizon
 * and the retry deadline must not split-brain across clock bases (review 2026-07-22). It is read
 * inside the arming method, after any preceding retry notice and token refresh, rather than
 * captured before refresh and passed in. Notice callbacks may advance a test clock too; the
 * cooldown starts when it is armed, not when the response headers were first received.
 */
public class RateLimitCooldown public constructor(
    private val clock: ElapsedClock,
    /** V4-47: WALL clock, used for exactly one thing — converting the provider's absolute reset
     *  instant (an ISO8601 time or epoch seconds in the 429 body) into the elapsed-clock DELAY this
     *  class stores. The two bases must never mix: every horizon above is elapsed, the provider
     *  speaks wall time, and comparing an epoch millisecond against an elapsed one reads as a reset
     *  ~50 years out. Defaulted, so every existing caller and test is unchanged. */
    private val wallClock: WallClock = WallClock(System::currentTimeMillis),
    /** V4-412: where the provider's word (its reset, the plan window it named spent) survives a
     *  restart; null keeps it in memory only, as before. The armed horizon is never stored. */
    store: ProviderHoldStore? = null,
) {
    // Latest-max arming; the provider's distant reset never extends this bounded selection horizon.
    private val rateLimited = LocalCooldown(clock)
    private val selection = LocalCooldown(clock)
    private val providerUnavailableUntilMs = AtomicLong(0L)

    private val holds = ProviderHolds(store)

    /** Where the hold a refusal put on this login itself is kept between restarts; none without a store. */
    public val loginHold: LoginHoldStore? = store?.loginHold()
    private var terminalCause: FailureCause.Provider.Limited? = null
    private var terminalUntilMs = 0L

    /** Identity of the last provider limit reading, independent of cooldown expiry and wall-clock changes. */
    @Volatile
    internal var limitReading: UUID? = null
        private set

    /** Called once for a classified provider refusal, before choosing whether to wait or move to another login. */
    public fun observeLimit() {
        limitReading = UUID.randomUUID()
    }

    /** Transport attribution is a write event, unlike a selector preview or a raw reading. */
    @Volatile
    internal var onAttributedLimit: Runnable? = null

    internal fun attributeLimit() {
        observeLimit()
        onAttributedLimit?.run()
    }

    /** A terminal refusal from this credential, only while its existing cooldown is active. Never persisted. */
    internal val terminalLimit: FailureCause.Provider.Limited?
        get() = synchronized(holds) { terminalCause.takeIf { clock() < terminalUntilMs && remainingMs() > 0L } }

    /** A native refusal belongs to this cooldown's credential, never to another caller on the head. */
    public var rateLimitReply: NativeReply?
        get() = holds.rateLimitReply
        set(value) { holds.rateLimitReply = value }

    /** V4-233: the plan window the upstream named as spent, held until the reset it named. Its own
     *  class, so this one keeps its function budget; a newer accepted request ends it ([acceptance]). */
    public val planHold: PlanHold = PlanHold(clock, wallClock, holds, StreamStart { acceptance().invoke() })

    init {
        val stored = holds.stored()
        val wallNow = wallClock()
        val ahead = { limit: PlanLimit -> limit.resetEpochSeconds * MS_PER_S > wallNow }
        // One model's week saved with no model (every build before Nov 3, 2026) cannot say which turns it refuses, and
        // the provider's reset those builds marked beside it came from the same refusal: neither holds the login again.
        // The next refusal of that model holds it for that model alone.
        val unmatched = stored.plan?.takeIf(PlanLimit::modelUnknown)
        val resetAt = stored.providerResetAtEpochSeconds?.takeIf { at ->
            at * MS_PER_S > wallNow && (unmatched == null || at > unmatched.resetEpochSeconds)
        }
        val plan = stored.plan?.takeIf { ahead(it) && unmatched == null }
        val models = stored.models.filter { ahead(it) && it.forOneModel }
        resetAt?.let { at ->
            providerUnavailableUntilMs.set(clock() + minOf(at * MS_PER_S - wallNow, MAX_PROVIDER_RESET_MS))
        }
        plan?.let(planHold::restore)
        models.forEach(planHold::restore)
        // The figures belong to the holds: with none left to fall from them, they are dropped from the file too.
        val read = stored.read.takeIf { plan != null || models.isNotEmpty() }.orEmpty()
        planHold.recall(read)
        holds.restored(stored, ProviderHold(resetAt, plan, models, read))
        if (rateLimitReply != null) arm(providerUnavailableForMs())
    }

    /** Merges active holds from another persisted [ProviderHold] into this live cooldown and persists to its store. */
    public fun adoptHold(hold: ProviderHold) {
        if (hold.isEmpty) return
        val beforeMs = providerUnavailableForMs()
        if (hold.read.isNotEmpty()) planHold.recall(hold.read)
        adoptReset(hold, wallClock())
        hold.models.filter(PlanLimit::forOneModel).forEach { planHold.hold(it, RetryNotice { }) }
        val remaining = providerUnavailableForMs()
        val reply = hold.rateLimitReply.takeIf { remaining > 0L } ?: return
        if (rateLimitReply == null || remaining > beforeMs) {
            rateLimitReply = reply
            arm(remaining)
        }
    }

    private fun adoptReset(hold: ProviderHold, wallNow: Long) {
        val unmatched = hold.plan?.takeIf(PlanLimit::modelUnknown)
        if (unmatched == null) hold.plan?.let { planHold.hold(it, RetryNotice { }) }
        val resetAt = hold.providerResetAtEpochSeconds ?: return
        if (resetAt * MS_PER_S <= wallNow) return
        if (unmatched != null && resetAt <= unmatched.resetEpochSeconds) return
        val delayMs = minOf(resetAt * MS_PER_S - wallNow, MAX_PROVIDER_RESET_MS)
        holds.refusing {
            providerUnavailableUntilMs.accumulateAndGet(clock() + delayMs) { current, candidate ->
                maxOf(current, candidate)
            }
            holds.providerReset(maxOf(resetAt, providerResetAt ?: 0L))
        }
    }

    /** The relative backoff alone. A live plan carries its own absolute reset for reporting. */
    internal val providerBackoffMs: Long
        get() = maxOf(0L, providerUnavailableUntilMs.get() - clock())

    /** The provider's reset as a wall instant in epoch seconds, or null when none is pending. */
    private val providerResetAt: Long?
        get() = providerBackoffMs.takeIf { it > 0L }
            ?.let { (wallClock() + it) / MS_PER_S }

    /** Restart clears the translated horizon, retaining the provider's reporting facts.
     *  A retained native refusal keeps its credential's bounded horizon, including one restored from
     *  an unexpired reset. Startup cannot erase that refusal, and reads never extend the re-probe ceiling. */
    public fun clear(): Unit = synchronized(holds) {
        if (rateLimitReply == null) {
            rateLimited.clear()
            terminalCause = null
        }
    }

    /** Account-pool restart escape hatch; separate so NF-01's legacy [clear] wall stays exact. Clears
     *  the selection cooldown only: the provider's reset is a report, and outlives the restart (V4-412). */
    internal fun clearUnavailable() {
        selection.clear()
    }

    /** Capture immediately before posting; invoke only on accepted headers. A newer refusal,
     *  including one learned at the same clock tick, survives this request's acceptance. [model] is the model the
     *  request asks for: its answer ends that model's week, never another's (PlanHold.clear). */
    public fun acceptance(model: String? = null): StreamStart {
        val posted = holds.posted()
        return StreamStart {
            holds.accepted(posted) {
                rateLimited.clear()
                selection.clear()
                providerUnavailableUntilMs.set(0L)
                holds.providerReset(null)
                planHold.clear(model)
                rateLimitReply = null
                terminalCause = null
            }
        }
    }

    /** Marks the account unavailable to future turns, bounded by NF-01's recovery ceiling. */
    public fun markUnavailable(pushbackMs: Long): Unit = holds.refusing {
        val now = clock()
        val providerDelay = pushbackMs.coerceIn(0L, MAX_PROVIDER_RESET_MS)
        // The elapsed-clock seam may be near Long.MAX_VALUE even though the delay is capped.
        val providerDelayLimit = Long.MAX_VALUE - now
        val providerUntil = now + minOf(providerDelay, providerDelayLimit)
        selection.arm(providerDelay)
        providerUnavailableUntilMs.accumulateAndGet(providerUntil) { current, candidate -> maxOf(current, candidate) }
        holds.providerReset(providerResetAt)
    }

    /** Remaining bounded account-selection cooldown (0 when the account may be selected). */
    public fun unavailableForMs(): Long = selection.remainingMs()

    /** Provider reset for reporting, capped at seven days; never used to keep an account unavailable.
     *  PUBLIC since V4-50: the admission plane reads it to put a real deadline on the wire, which is
     *  the only place a client can act on it. Still never gates selection.
     *  V4-412: a held PLAN window is the provider naming its reset too (ChatGPT does it in the 429
     *  body, before any reset capture runs), so it counts: status and usage read the longer of the two. */
    public fun providerUnavailableForMs(): Long =
        maxOf(providerBackoffMs, planHold.forMs())

    /** V4-47: capture the provider's own reset from the 429 body, at ARM time and NOT gated on
     *  pooledAccount — markUnavailable is the only other writer and it fires only for pooled turns
     *  over the 15s ceiling, so on a single-account head (every head the operator runs) the reset was
     *  never recorded at all.
     *
     *  An ABSOLUTE instant is preferred over a duration in every branch: it survives clock skew and
     *  it is the fact the operator needs to read — the live muse body says "resets at 20:02:52Z"
     *  where the Retry-After header says only 5301000ms. The body is upstream-controlled text, so
     *  the result is bounded by MAX_PROVIDER_RESET_MS and the caller may always clear() it. */
    public fun captureProviderReset(lift: Lift) {
        // An ABSOLUTE instant arrives on the WALL base and becomes a DELAY here; a duration is already a delay.
        // Mixing the bases is the bug this shape prevents: an epoch millisecond compared against this class's
        // elapsed clock reads as a reset decades out. Since slice 3 the instant arrives READ, by the reply's own
        // reader, which took it from the reset header or the body's own spelling (each vendor's, in its own reader:
        // MuseReplies for Muse); a pushback the Retry-After header asked for is not the provider naming a reset, and
        // arm() already holds that one.
        val at = (lift as? Lift.At)?.takeIf { it.source != LiftSource.RETRY_AFTER } ?: return
        val wallNow = wallClock()
        val delayMs = at.at.toEpochMilli() - wallNow
        if (delayMs <= 0) return
        holds.refusing {
            providerUnavailableUntilMs.accumulateAndGet(clock() + minOf(delayMs, MAX_PROVIDER_RESET_MS)) { c, n ->
                maxOf(c, n)
            }
            holds.providerReset(providerResetAt)
        }
    }

    /** NF-01: remaining armed cooldown (0 when idle) — surfaced so doctor/status views can name
     *  WHY a login is marked limited (NF-10/JW-11 read this). */
    public fun remainingMs(): Long = rateLimited.remainingMs()

    /** UP-001's arming site: a retryable status carrying an absurd Retry-After arms the same
     *  horizon a 429 does. Reads the clock at the call, exactly as the inline
     *  `val until = clock() + minOf(...)` it replaced. NF-01: at most MAX_RATE_LIMIT_COOLDOWN_MS — the
     *  full pushback rides in the upstream body the caller's GIVE_UP surfaces; only the
     *  horizon clamps, and the clamp and the latest-max accumulate live in this one place. */
    public fun arm(pushbackMs: Long): Unit = holds.refusing {
        rateLimited.arm(pushbackMs)
    }

    /** A turn left this login on a limit: it moved to another login, or it ended or held (failure-handling slice 4,
     *  where RetryEngine decides which; until slice 5 a hold ends the turn). The provider's own reset is captured, a
     *  plan window it named spent is held until that reset, the native reply is kept for a client that reads it, and
     *  the login is marked limited for steering and status. A pooled login facing a pushback past the floor is also
     *  marked unavailable, so selection moves the next turn at once. Returns the hold the plan window armed, or null.
     *  Re-arming an armed horizon is a max() and costs nothing. */
    internal fun limitLeft(left: LimitLeft, onRetry: RetryNotice): Long? {
        // One model's week leaves the login serving every other model (Nov 3, 2026): that week is held for its model
        // alone, and nothing of the login is marked, so selection keeps the login for the turns of every other. One
        // whose model the caller never said holds nothing at all, the login least of all (review of #459).
        val plan = left.planLimit
        return when {
            plan?.forOneModel == true -> planHold.hold(plan, onRetry)
            plan?.modelUnknown == true -> null
            else -> loginLeft(left, onRetry)
        }
    }

    /** A limit of the whole login: the provider's reset, its reply, the plan window it named and the horizon, as
     *  [limitLeft] describes. */
    private fun loginLeft(left: LimitLeft, onRetry: RetryNotice): Long? = synchronized(holds) {
        captureProviderReset(left.lift)
        rateLimitReply = left.native
        val planned = left.planLimit?.let { planHold.hold(it, onRetry) }
        val pushback = planned ?: left.loginPushbackMs ?: DEFAULT_RATE_LIMIT_COOLDOWN_MS
        val header = left.pushbackMs?.let { "${it}ms" } ?: "ABSENT"
        val armed = minOf(pushback, MAX_RATE_LIMIT_COOLDOWN_MS)
        onRetry("429 rate limit: Retry-After header $header, arming ${armed}ms on this login")
        if (left.pooled && (left.pushbackMs ?: 0L) > HOLD_FLOOR_MS) {
            selection.arm(pushback)
            onRetry("429 Retry-After exceeds the same-account wait ceiling; account unavailable for ${armed}ms")
        }
        arm(pushback)
        terminalCause = left.cause?.takeIf { it.isExhausted }
        // Later unrelated arms cannot resurrect this refusal once its own bounded horizon has expired.
        terminalUntilMs = rateLimited.untilMs
        planned
    }
}

/** An in-memory steering deadline. Only provider facts belong in the durable hold store. */
private class LocalCooldown(private val clock: ElapsedClock) {
    private val until = AtomicLong(0L)
    val untilMs: Long get() = until.get()

    fun arm(pushbackMs: Long) {
        val delay = pushbackMs.coerceIn(0L, MAX_RATE_LIMIT_COOLDOWN_MS)
        val at = minOf(clock(), Long.MAX_VALUE - delay) + delay
        until.accumulateAndGet(at) { current, candidate -> maxOf(current, candidate) }
    }

    fun clear() = until.set(0L)

    fun remainingMs(): Long = maxOf(0L, untilMs - clock())
}

/** What a turn that left a login on a limit knew of it: the reset the provider stated ([lift]), the pushback its
 *  Retry-After asked for, the plan window it named spent, its native reply, and whether the login is one of a pool. */
internal data class LimitLeft(
    val lift: Lift,
    val pushbackMs: Long?,
    val planLimit: PlanLimit?,
    val native: NativeReply?,
    val pooled: Boolean,
    val cause: FailureCause.Provider.Limited? = null,
) {
    val loginPushbackMs: Long?
        get() = pushbackMs?.let { if (cause?.window == null) minOf(it, MAX_RATE_LIMIT_COOLDOWN_MS) else it }
}

// How long a 429 that carries no Retry-After (the ChatGPT backend's bare
// {"detail":"Rate limit exceeded"}) marks its login limited for steering and status. Short
// enough that a recovered account is chosen again within one client-retry cycle.
internal const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 20_000L

// NF-01: ceiling on the ARMED horizon, whatever the pushback says. ChatGPT quota errors
// legitimately carry multi-day resets (142h observed 2026-07-26) and accumulateAndGet(max)
// makes the longest value ever seen win permanently — one malformed pushback would mark the
// login limited, for steering and status, with no operator escape short of killing the daemon.
// 120s lets a recovered account be chosen again inside one client-retry cycle; the true
// pushback still reaches the operator in the surfaced upstream body.
//
// Internal since the client recheck (Oct 12): the client's deadline is now ClientRecheck's 30 s in :features-turns,
// not this ceiling, so no other module reads it.
internal const val MAX_RATE_LIMIT_COOLDOWN_MS: Long = 120_000L

// A saturated or hostile header must not poison reset reporting after the local re-probe opens.
// Seven days preserves legitimate multi-day resets while bounding the reporting-only state too.
private const val MAX_PROVIDER_RESET_MS = MAX_HOLD_MS
