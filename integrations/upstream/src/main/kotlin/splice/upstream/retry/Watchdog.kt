// PORT-OF: server/src/codex/stream.mjs idle-watchdog block @ pre-public-port-baseline — invariants (the v35
// headline fix IS the spec): BEFORE the client has been handed any output the idle limit is
// firstByteTimeout — a big-context prefill (compaction re-reading ~160k tokens) is legitimately
// silent for minutes; reaping prefill on streamIdle caused the abort->retry->cold-re-read loop
// ("compaction ate my quota"). AFTER the first client content frame the limit is streamIdle.
// The legacy totalCap bounds time without protocol progress, not elapsed generation time.
// Model/tool/reasoning events renew it; transport keepalives do not. Poll interval is
// min(15s, max(250ms, tier/3)) for the tighter of the two idle tiers.
// The fired reason is a TYPED SENTINEL set BEFORE cancelling, so catch sites can tell
// watchdog-fired from client-gone from shutdown.
//
// 2026-09-01 — THE TIER IS THE CLIENT FRAME, NOT THE BYTE. The port flipped tiers on the first
// upstream BYTE (markByte on the raw SSE read / the first WS event). That is the wrong signal for a
// handshake-first protocol: the Responses API answers within 1-5s with response.created /
// response.in_progress — bytes, but no output — and the model then reasons silently over the whole
// prefill. So the v35 spec was defeated by the very stream it protected: the handshake pinned every
// compaction to the short streamIdle tier before a single token existed. Live: 109 codex
// compactions in one day (gpt-5.6-sol, 1.0-1.2MB upstream bodies) died at "no completion within
// the 180s idle cap" with first_byte=1-5s and NO first delta, each failure re-sent cold by the
// client, three sessions looping in parallel. The successful ones that day had first deltas at
// 17s..111s — the same silence, one tier apart. The tier now reads the round's own
// [ClientFrameEmitted] probe (CONTENT_FRAMES_OUT above the round's baseline — the same fact G5
// keys reissue on): until the client has seen content, the silence is prefill/reasoning and the
// first-output cap applies; after it, the stream is mid-output and streamIdle applies. Bytes still
// TOUCH the slot (liveness: a keepalive resets idleness); they no longer choose the limit. A COMPACT
// turn has NO first-output tier (WatchdogBudget.forCompact, wired at TurnDriveFactory) — its wall is
// launchTotalCap alone: the first compaction on the corrected tier still died silent at 300s, and
// raising the tier to totalCap instead of removing it left two pollers flipping a coin over which
// verdict named the stall (gate run 33575037270).
package splice.upstream.retry

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splice.core.failure.FailureCause
import splice.core.failure.Stall
import splice.core.turn.WatchdogBudget
import splice.core.util.Cancellables
import splice.core.util.ElapsedClock
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.MonoClock
import splice.upstream.ClientFrameEmitted
import splice.upstream.NEVER_PINGED_MS
import splice.upstream.PathEvidence
import splice.upstream.PathLiveness
import splice.upstream.ProviderProbe
import splice.upstream.Ticker
import splice.upstream.WatchdogHeld
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.transport.KEEPALIVE_DEAD_PEER_S
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

public sealed class WatchdogFired {
    /** What a round's own outcome names a turn that ended on this verdict: a provider silent past a tier, or the
     *  turn's whole no-progress budget spent. */
    public abstract val cause: FailureCause

    /** [sawClientFrame] names the FAMILY of tier that judged the silence — false: the first-output
     *  tier ([WatchdogBudget.firstByteTimeout]), true: a mid-output tier — and [limitMs] is that
     *  tier's cap, so a terminal message can name the number that fired. V4-116 added a THIRD tier
     *  inside the mid-output family ([WatchdogBudget.stallReanchor], read as a min against
     *  [WatchdogBudget.streamIdle]); a holder that needs to tell the two apart compares [limitMs]
     *  against streamIdle, which is what TurnWatchdog's own hold line does. [deadline] says the operator's own deadline
     *  ended it ([WatchdogBudget.streamDeadline], #791): the model said nothing for [limitMs] after content had reached
     *  the client, a gateway timeout the team server's ledger records as one. */
    public data class Idle(
        val idleMs: Long,
        val sawClientFrame: Boolean,
        val limitMs: Long,
        val deadline: Boolean = false,
    ) : WatchdogFired() {
        public val tier: String get() = if (sawClientFrame) MID_OUTPUT_TIER else FIRST_OUTPUT_TIER

        override val cause: FailureCause
            get() = FailureCause.Path.Stalled(if (sawClientFrame) Stall.IDLE else Stall.FIRST_BYTE)
    }

    /** Legacy type name. The final turn boundary measures silence since protocol progress. */
    public data class TotalCap(val elapsedMs: Long) : WatchdogFired() {
        public var idleMs: Long = elapsedMs
            internal set
        public var limitMs: Long = elapsedMs
            internal set

        /** The session's own wall ended the turn, 30 s before the client's timeout, rather than its no-progress cap
         *  (failure-handling slice 5): a path that stays alive is held to the wall, then ended. */
        public var atWall: Boolean = false
            internal set

        override val cause: FailureCause
            get() = FailureCause.Splice.TurnBudgetSpent(limitMs, beforeFirstAttempt = false, atWall = atWall)

        /** Shared by the stream outcome and cancellation seal on every transport. */
        public val retryMessage: String
            get() = if (atWall) {
                "splice reached the session time limit; retry"
            } else {
                "splice progress timeout expired after ${limitMs}ms without upstream progress; retry"
            }
    }
}

public class TurnWatchdog(
    private val budget: WatchdogBudget,
    // Default is monotonic — sleep/wake/NTP must not invent stalls or freeze totalCap.
    private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
    // HD-19: the poll cadence of both loops below. ProcessTicker is `delay(intervalMs); true`, so
    // production paces exactly as it did; a test wires a ticker that returns instantly and can stop
    // the loop after N samples instead of racing a cancellation against a real 250ms..15s sleep.
    private val ticker: Ticker = ProcessTicker(),
    /** Where the one "held on a live path" line goes; the head tags it. No-op by default. */
    private val log: LogSink = LogSink {},
    /** Where an out-of-band [ProviderProbe] runs (V4-125). A SEAM rather than `Dispatchers.IO` at the
     *  call site: the tree injects its dispatchers, and a test that wants to prove the poller is not
     *  blocked by a slow probe needs to replace it. Defaulted so every existing construction site —
     *  production and the whole idle-tier test family — is untouched. */
    private val probeDispatcher: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    private val firedRef = AtomicReference<WatchdogFired?>(null)
    private val heldRef = AtomicReference<WatchdogHeld?>(null)

    /** The current round's live-path evidence; a completed round must not keep the next gap alive. */
    private val roundPath = AtomicReference<PathLiveness?>(null)
    private val capHeld = AtomicBoolean(false)

    private val startedAt = clock()
    private val progressLock = Any()
    private var progressedAt = startedAt

    // Failure-handling slice 5: a turn held for its cause to lift makes no progress and spends none of its cap.
    // Guarded by [progressLock], as the cap's verdict is, so a hold begins before that verdict or after it.
    private var holding = false

    @Volatile private var wallAtMs: Long = Long.MAX_VALUE

    /** The turn holds for its cause to lift: its cap waits until [holdEnded]. */
    public fun holdStarted() {
        synchronized(progressLock) { holding = true }
    }

    /** The hold ended: the cap counts again from now. */
    public fun holdEnded() {
        synchronized(progressLock) {
            progressedAt = maxOf(progressedAt, clock())
            holding = false
        }
    }

    /** The session's wall falls at [atMs] on this watchdog's clock, less the margin: a live path is held no later. */
    public fun wallAt(atMs: Long) {
        wallAtMs = atMs
    }

    /** Only protocol progress renews this deadline, never transport pings or client keepalives. */
    public fun progress(): Unit = synchronized(progressLock) {
        if (firedRef.get() !is WatchdogFired.TotalCap) progressedAt = maxOf(progressedAt, clock())
    }

    /** The same renewable budget governs the turn poller, independent readers and retry admission. */
    public fun remainingMs(): Long = synchronized(progressLock) {
        (budget.totalCap.inWholeMilliseconds - (clock() - progressedAt)).coerceAtLeast(0L)
    }

    public val fired: WatchdogFired? get() = firedRef.get()

    /** Whether the operator's deadline ([WatchdogBudget.streamDeadline], #791) ended the turn: a gateway timeout. */
    public val timedOut: Boolean get() = (firedRef.get() as? WatchdogFired.Idle)?.deadline == true

    /** Set once, at the first poll that held a silent round on a live path; null when no poll did. */
    public val held: WatchdogHeld? get() = heldRef.get()

    /** Round boundary. The idle TIER needs no reset any more — [launchIn] reads the round's own
     *  client-frame probe on every poll, and a fresh round starts from a fresh baseline — but the
     *  DR-7 half stays: a stale IDLE sentinel is cleared. The sentinel is sticky by design so the
     *  terminal decision can name why a round died, but a salvaged round is followed by another
     *  round — and a sentinel left set makes every later round terminate as "stalled" no matter how
     *  healthy it is, and re-vetoes the continuation gates. Only Idle is cleared, and only by CAS:
     *  TotalCap is a WHOLE-TURN verdict that no new round may erase, and a compareAndSet against
     *  the exact observed value cannot race away a fire landing at this instant. */
    public fun resetRound() {
        firedRef.get()?.let { if (it is WatchdogFired.Idle) firedRef.compareAndSet(it, null) }
    }

    /** Paced to the TIGHTER idle tier. All three idle tiers are sampled by the same poller, and a
     *  cap shorter than streamIdle/3 (a test rig, or an operator wanting a fast pre-output verdict)
     *  would otherwise be sampled too late to matter — the rule [launchTotalCap] already applies
     *  against totalCap. Production (180s/300s, and the armed 20s stall tier) still lands on the 15s
     *  ceiling; a stall tier below ~45s is what pulls the cadence down, which is exactly the tier
     *  whose whole purpose is to fire sooner than the others. */
    public fun pollInterval(): Duration {
        val tighter = minOf(budget.streamIdle, budget.firstByteTimeout, budget.stallReanchor, budget.streamDeadline)
            .inWholeMilliseconds / IDLE_DIVISOR
        return tighter.coerceIn(MIN_POLL_MS, MAX_POLL_MS).milliseconds
    }

    /**
     * Launch the sibling poller: watches [slot] IDLENESS against the tier [clientFrame] selects, and
     * on breach sets the typed sentinel FIRST, then cancels [target]. Cancel the returned job on
     * clean exit.
     *
     * [clientFrame] is the ROUND's probe (SseRoundDriver baselines CONTENT_FRAMES_OUT per round):
     * false = the client has seen no content this round, so the silence is prefill/reasoning and
     * the first-output cap applies; true = mid-output, so the tighter of streamIdle and the head's
     * armed stall-re-anchor tier applies (V4-116 — a breach of that tier is a round to RESUME, not
     * a turn to end, and the translator reports it with its salvage exactly as a truncation). See the file header for
     * why this is a frame and not a byte. A fold round's BUFFERED final output (held back until the
     * terminal proves the round) and a non-stream turn (no client frames are ever written) read as
     * "no client frame" and so sit on the first-output cap — the lenient side, and literally true:
     * nothing has reached the client yet.
     *
     * DR-7: [target] is a ROUND, not the turn — the SSE path parents a job to the turn job and
     * aborts that round's body channel, so the translator survives to report the stall WITH its
     * salvage. Total elapsed is NOT sampled here any more; see [launchTotalCap].
     *
     * [pathPulse] is the round's SOCKET liveness (2026-09-06), and it is what separates the two
     * things an idle tier cannot tell apart on its own: a model reasoning in silence and a path that
     * died. The ChatGPT backend pings its WebSocket every ~20 s whether or not the model has spoken
     * (InboxListener.onPing, probed live), so a round past its tier whose last ping is within
     * [PATH_PING_GRACE_MS] is HELD — polled on, not reaped — and only a round whose path has also
     * gone quiet is reaped. The live day that earned this (2026-09-05): eleven gpt-6-astra and
     * gpt-5.6-sol turns were reaped at exactly the 300 s first-output tier, with the socket's last
     * server ping 5-20 s old on every close line, and each re-POSTed cold from the client; the
     * model's own answers on that head take 300-750 s of silence before the first delta. Idle is a
     * stall detector, not a budget (operator, DR-7): a live round is held to the session's wall,
     * which [launchTotalCap] ends before the client's own timeout.
     *
     * V4-125 — EVERY TRANSPORT PASSES A PULSE NOW, and this paragraph used to end by saying the SSE
     * path passed none and judged exactly as before. That was the defect: with no pulse the default
     * reading is [NEVER_PINGED_MS], so every SSE round past its tier was reaped by construction, and
     * the idle tier was a verdict on a transport that had no way to answer it. An SSE body carries no
     * heartbeat, so its evidence is [PathEvidence.OPEN_CONNECTION] — the connection is still open and
     * has not errored — which the transport's TCP keepalive makes a bounded claim rather than an
     * assumption: a peer that stops answering probes has its socket error out within 25 s, and
     * that read error is what ends the round (as a tear the re-anchor machinery already owns), never
     * this tier. The tier asks; the path answers; only a path that cannot answer is reaped.
     */
    public fun launchIn(
        scope: CoroutineScope,
        slot: InflightGate.Slot,
        target: Job,
        clientFrame: ClientFrameEmitted,
        path: PathLiveness = PathLiveness(),
    ): Job {
        roundPath.set(path)
        return scope.launch {
            while (isActive) {
                // pollInterval() is coerced to 250ms..15s, so inWholeMilliseconds is the exact value
                // delay(Duration) would have used (its <1ms coerceAtLeast(1) rounding is unreachable here).
                if (!ticker.awaitTick(pollInterval().inWholeMilliseconds)) return@launch
                val seen = clientFrame()
                // #791: the operator's deadline counts the model's silence since its last protocol progress, which a
                // keepalive or a ping never renews, and no live path holds it off.
                val silent = synchronized(progressLock) { clock() - progressedAt }
                val pastDeadline = budget.pastDeadline(silent, seen)
                // DR-7: totalCap is NOT sampled here any more. [launchTotalCap] owns the only
                // whole-turn cancel, and it targets the turn job; this poller now targets a single
                // ROUND, so raising a TotalCap verdict from here would reap one round and let the
                // fold loop open the next — spending past the cap under a name that means "stop".
                // One breach kind per poller, each cancelling the scope it actually owns.
                if (pastDeadline) {
                    val deadlineMs = budget.streamDeadline.inWholeMilliseconds
                    firedRef.compareAndSet(null, WatchdogFired.Idle(silent, true, deadlineMs, deadline = true))
                    target.cancel()
                    return@launch
                }
                val dead = deadSilence(slot, clientFrame, path)
                if (dead != null) {
                    firedRef.compareAndSet(null, dead)
                    target.cancel()
                    return@launch
                }
            }
        }.also { poller -> val _ = poller.invokeOnCompletion { roundPath.compareAndSet(path, null) } }
    }

    /** The verdict on a round silent past its tier on a path that cannot answer; null for any other round.
     *
     *  Idle is a probe, never an error (Oct 12): every tier asks the path first, the stall re-anchor tier included. A
     *  model thinking in silence on a live path is held; only a path that cannot answer is reaped, and on the stall
     *  tier that reap is the re-anchor that resumes it. Asking suspends, for as long as a connect takes, and the round
     *  goes on meanwhile: the verdict is on the silence as it stands once the path has answered, never on the one that
     *  made this poll ask. */
    private suspend fun deadSilence(
        slot: InflightGate.Slot,
        clientFrame: ClientFrameEmitted,
        path: PathLiveness,
    ): WatchdogFired.Idle? {
        val asked = silencePastTier(slot, clientFrame) ?: return null
        val pingAgo = path.pingAgoMs()
        if (path.agrees(pingAgo, probeDispatcher)) {
            hold(asked, pingAgo, path.evidence)
            return null
        }
        return silencePastTier(slot, clientFrame).takeIf { roundPath.get() === path }
    }

    /** The round's silence against the tier its client frame selects, or null while it is inside that tier. The frame
     *  is read first: one that lands between the two reads came with bytes that ended the silence. */
    private fun silencePastTier(slot: InflightGate.Slot, clientFrame: ClientFrameEmitted): WatchdogFired.Idle? {
        val seen = clientFrame()
        val limitMs = budget.idleLimit(seen).inWholeMilliseconds
        val idleMs = slot.idleForMs()
        return if (idleMs >= limitMs) WatchdogFired.Idle(idleMs, seen, limitMs) else null
    }

    /** Record the hold once and say so once; every later poll that holds is the same fact. */
    private fun hold(silence: WatchdogFired.Idle, pingAgoMs: Long, evidence: PathEvidence) {
        val (idleMs, seen, limitMs) = silence
        if (!heldRef.compareAndSet(null, WatchdogHeld(idleMs, limitMs, pingAgoMs, seen, evidence))) return
        // The tier is NAMED, not assumed, for the reason the file header gives about the pre-output
        // cap: a mid-output hold on the armed stall tier is a different machine from one on
        // streamIdle, and a line that called a 20 s tier "mid-output" would hide the very knob an
        // operator lowered this week. A tighter limit than streamIdle is exactly "the stall tier is
        // the one that fired".
        val tier = when {
            !seen -> FIRST_OUTPUT_TIER
            limitMs < budget.streamIdle.inWholeMilliseconds -> "mid-output stall re-anchor"
            else -> MID_OUTPUT_TIER
        }
        // The EVIDENCE is named, not assumed, for the same reason the tier above is: the two
        // transports prove liveness differently, and the line that said "last server ping" for both
        // reported a heartbeat the SSE path does not have (V4-125). The SSE arm deliberately prints
        // NO age: the reading it holds on is "still open", which is not a dated event, and inventing
        // a number for it would be the same false precision in a new place.
        log(
            "silent ${idleMs / MS_PER_S}s past the ${limitMs / MS_PER_S}s $tier tier on a live path " +
                "(${proof(evidence, pingAgoMs)}); holding the round while the path lives\n",
        )
    }

    private fun proof(evidence: PathEvidence, pingAgoMs: Long): String = when (evidence) {
        PathEvidence.SERVER_PING -> "last server ping ${pingAgoMs / MS_PER_S}s ago"
        PathEvidence.OPEN_CONNECTION ->
            "upstream connection open, no read error; keepalive ends a dead peer within ${KEEPALIVE_DEAD_PEER_S}s"
    }

    /** Whether the current round proves its path is alive, so silence waits for the session's wall. */
    private suspend fun capHolds(): Boolean {
        val path = roundPath.get() ?: return false
        val pingAgo = path.pingAgoMs()
        if (!path.agrees(pingAgo, probeDispatcher)) return false
        if (capHeld.compareAndSet(false, true)) {
            log(
                "no protocol progress past the ${budget.totalCap.inWholeSeconds}s cap on a live path " +
                    "(${proof(path.evidence, pingAgo)}); holding the turn until its session's wall\n",
            )
        }
        return true
    }

    /** The final turn deadline, also armed while no stream is open. Only protocol progress
     *  renews it, so headers-wait, retries, refresh and between-round gaps remain bounded.
     *  A live round holds to the session's wall; a cause hold pauses its progress budget.
     *  The legacy name is retained for callers. [launchIn] still owns round-level idle tiers.
     *  The typed sentinel is set before cancellation, and both client and independent-source
     *  pollers read this same renewal state. */
    public fun launchTotalCap(scope: CoroutineScope, target: Job): Job =
        scope.launch {
            // Paced against totalCap as well as streamIdle: pollInterval() alone is streamIdle/3,
            // so a cap tighter than the idle budget would be sampled too late to matter.
            val capThird = budget.totalCap.inWholeMilliseconds / IDLE_DIVISOR
            val interval = minOf(
                pollInterval().inWholeMilliseconds,
                capThird.coerceIn(MIN_POLL_MS, MAX_POLL_MS),
            ).milliseconds
            // Same coercion floor (250ms) as launchIn, so this is delay(interval)'s exact value.
            while (isActive && ticker.awaitTick(interval.inWholeMilliseconds)) {
                val expired = Cancellables.runCatchingBestEffort { totalCapExpired() }
                    .onFailure { HandledFailures.record("upstream.watchdog.total_cap_tick", it) }
                    .getOrDefault(false)
                if (expired) {
                    target.cancel()
                    return@launch
                }
            }
        }

    private suspend fun totalCapExpired(): Boolean {
        val atWall = clock() >= wallAtMs
        val due = atWall || (progressLapsed && !capHolds())
        return due && progressExpired(atWall)
    }

    private val progressLapsed: Boolean
        get() = synchronized(progressLock) {
            !holding && clock() - progressedAt >= budget.totalCap.inWholeMilliseconds
        }

    /** Renewal, a hold's start and expiry share a lock: neither an observed event nor a hold that began while the path
     *  was asked can race a stale sample. A held turn is ended by its hold, which keeps the wall itself. */
    private fun progressExpired(atWall: Boolean): Boolean = synchronized(progressLock) {
        val now = clock()
        val idle = now - progressedAt
        if (holding) return@synchronized false
        if (!atWall && idle < budget.totalCap.inWholeMilliseconds) return@synchronized false
        val cap = WatchdogFired.TotalCap(now - startedAt).also {
            it.idleMs = idle
            it.limitMs = budget.totalCap.inWholeMilliseconds
            it.atWall = atWall
        }
        firedRef.updateAndGet { previous -> previous as? WatchdogFired.TotalCap ?: cap }
        true
    }
}

private const val IDLE_DIVISOR = 3
private const val MIN_POLL_MS = 250L
private const val MAX_POLL_MS = 15_000L

// A held round's log and a stalled round's client message name the same tiers.
private const val FIRST_OUTPUT_TIER = "first-output"
private const val MID_OUTPUT_TIER = "mid-output"

// why: milliseconds in a second — dividing a millisecond figure by it reads seconds
public const val MS_PER_S: Long = 1000L
