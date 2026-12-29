// PORT-OF: server/src/upstream/gate.mjs @ pre-public-port-baseline — invariants: FIFO admission; maxInflight
// read FRESH per admission decision (live-PATCHable, 0 = unlimited — kotlinx Semaphore is
// banned here: it cannot hot-resize); Slot carries touch()/idleFor() for the watchdog;
// release is idempotent and admits the next waiter under the CURRENT limit.
// STRICT IMPROVEMENT (recorded in ledger, invisible to golden fixtures): a waiter cancelled
// while queued frees its queue spot via invokeOnCancellation — the Node gate's queued promise
// had no cancellation path and a dead request still consumed its FIFO turn.
// STRICT IMPROVEMENT (G21): the queue itself is now boundable via maxQueued (0 = unlimited,
// same convention as maxInflight) — overflow is answered synchronously as
// [InflightGate.Admission.AtCapacity] rather than growing the waiter queue without limit.
// V4-114: that overflow used to be a thrown GatewayAtCapacityException. `acquire` ANSWERS a
// question — "do I get a slot" — so both answers ride its return type and the caller's `when` is
// compiler-checked (kt-no-exception-as-outcome). Nothing about FIFO order or the permit hand-off
// changed; only the channel the refusal travels on.
// V4-213: the gate MEASURES what the Node gate reported and this port had dropped to literals —
// acquired/released/waited, the mean queue wait, and one live reading per slot it holds (label,
// compact, phase connect|streaming, age, idle) — and [snapshot] takes all of it under the lock.
// A slot counts as acquired, and is listed, only once its permit is DELIVERED: a waiter cancelled
// between admission and delivery hands its permit back through [returnUndelivered] and never
// appears, and a waiter cancelled while queued never reaches either.
package splice.upstream.retry

import kotlinx.coroutines.suspendCancellableCoroutine
import splice.core.head.GateCounts
import splice.core.head.GateSlot
import splice.core.head.GateWait
import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.upstream.TurnEnd
import splice.upstream.retry.gate.InflightCapacity
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import splice.upstream.retry.gate.GateAdmission as Turn
import splice.upstream.retry.gate.GateWaiter as Waiter

public class InflightGate(
    private val maxInflight: LiveLimit,
    maxQueued: LiveLimit = LiveLimit { 0 },
    // Default is monotonic — wall-clock jumps must not invent idle timeouts or freeze slots.
    private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) {
    private val lock = Any()
    private val capacity = InflightCapacity(maxInflight, maxQueued)
    private var inflight = 0
    private val queue = ArrayDeque<Waiter>()

    /** The admitted permits each session still reads a source on, the one retained last at the end. A permit is listed
     *  under a session exactly while it holds a lease of that session ([InflightSlotState.readers]). */
    private val sources = ConcurrentHashMap<String, List<Slot>>()

    /** A matching session may prepare one continuation on each source permit it already holds, the newest first. */
    public fun resumeSource(session: String?): Slot? =
        session?.let { asked -> sources[asked]?.asReversed()?.firstNotNullOfOrNull { it.resume(asked) } }

    // Traffic is read and changed only under [lock], alongside the permit transition it observes.
    private val traffic = InflightTraffic()

    // Transition calls hold lock: gate -> recorder -> accumulator. The observer must only accumulate/enqueue
    // bounded memory, with no serialization, filesystem/network I/O or callback into this gate.
    internal val observations = GateObservationState(
        GateReadingSource {
            GateReading(
                inflight,
                queue.size,
                maxInflight(),
                queue.peekFirst()?.let { clock() - it.queuedAt } ?: 0L,
                traffic.refused,
                traffic.queuedCancelled,
            )
        },
    )

    public data class Snapshot(
        val inflight: Int,
        val queued: Int,
        val limit: Int,
        /** What the gate has delivered, released and made wait since it was built. */
        val traffic: GateCounts,
        /** One reading per slot held, oldest first. */
        val live: List<GateSlot>,
        /** One reading per queued waiter, oldest first. */
        val waiting: List<GateWait> = emptyList(),
    )

    public fun snapshot(): Snapshot = synchronized(lock) {
        val now = clock()
        Snapshot(
            inflight = inflight,
            queued = queue.size,
            limit = maxInflight(),
            traffic = traffic.counts(),
            live = traffic.readings(now),
            waiting = queue.map { GateWait(it.session, now - it.queuedAt) },
        )
    }

    /** Explicit periodic/config-change sample. Ordinary status reads never mutate observation state.
     *
     *  It also admits whoever the CURRENT limit now lets in. A live raise of maxInflight is a config change, and
     *  nothing else wakes the queue for it: the waiters are each blocked on their own request and send nothing new,
     *  so before this the raise waited for some other request on the head, or for a long stream to end. */
    public fun sampleObservations() {
        val toResume = synchronized(lock) { drainAdmissibleLocked().also { observations.record() } }
        GateResumptions.resume(toResume, this)
    }

    /** What [acquire] answers. The refusal is a VALUE, not a throw: a `RuntimeException` subclass
     *  the caller had to know to catch by name was indistinguishable at any broad catch from a real
     *  invariant break, and no signature announced that a refusal existed (V4-114). */
    public sealed class Admission {
        /** The admitted permit. [slot] MUST be released exactly once. [ConsistentCopyVisibility]: the
         *  generated copy() is as internal as the constructor, so no caller mints a second permit. */
        @ConsistentCopyVisibility
        public data class Acquired internal constructor(public val slot: Slot) : Admission()

        /** maxQueued is full: this request was never queued and holds no permit. */
        public data object AtCapacity : Admission()
    }

    public suspend fun acquire(): Admission = acquire(null)

    /** Waits in the bounded queue if the previous source continuation is still releasing.
     * Its release retries the source loan, so a result never waits on its own reader's permit. */
    public suspend fun acquire(session: String?): Admission {
        // DR-147: DRAIN BEFORE SELF-ADMITTING. The fast path used to ask only "is there capacity?",
        // so after a live PATCH raised maxInflight nothing woke the waiters already parked — the
        // queue is drained solely by release(), and with every slot held by a long-lived SSE stream
        // there is no release to come. Newcomers were admitted straight past waiters that had been
        // queued for the whole backlog, so the operator's relief PATCH did nothing until a stream
        // ended, and the file's own "FIFO admission" and "live-PATCHable" claims were both false.
        // Draining under the CURRENT limit and self-admitting only behind an empty queue makes the
        // raise take effect immediately and keeps admission in arrival order.
        val (toResume, borrowed, admitted) = synchronized(lock) {
            val drained = drainAdmissibleLocked()
            val held = resumeSource(session)
            val canSelfAdmit = held == null && capacity.admits(inflight) && queue.isEmpty()
            if (canSelfAdmit) inflight += 1
            observations.record()
            Triple(drained, held, canSelfAdmit)
        }
        GateResumptions.resume(toResume, this)
        if (borrowed != null) return Admission.Acquired(borrowed)
        val turn = if (admitted) Turn.Immediate else awaitTurn(session)
        return turn.answer(this)
    }

    /** A delivered permit becomes a live slot: counted, its wait added when it queued, and listed
     *  until it is released. Only a caller that got its permit reaches here. */
    internal fun deliver(waitedMs: Long?): Slot {
        val slot = Slot(this, clock, heldMs = waitedMs)
        synchronized(lock) {
            traffic.delivered(slot, waitedMs)
            observations.record()
        }
        return slot
    }

    /** Whether, and how, this waiter came to hold a permit ([Turn]). */
    private suspend fun awaitTurn(session: String?, allowQueueOverflow: Boolean = false): Turn {
        val waiter = Waiter(session = session)
        var admittedNow = false
        var rejected = false
        val admitted = suspendCancellableCoroutine { cont ->
            val outcome = synchronized(lock) {
                // Source release or fresh capacity may have appeared since the fast path.
                waiter.borrowed = resumeSource(session)
                waiter.settleLocked(
                    cont = cont,
                    now = clock(),
                    canAdmit = capacity.admits(inflight) && queue.isEmpty(),
                    canQueue = allowQueueOverflow || capacity.queues(queue.size),
                    ops = object : Waiter.WaiterSettlement {
                        override fun takePermit() {
                            inflight += 1
                        }
                        override fun enqueue(waiter: Waiter) {
                            queue.addLast(waiter)
                        }
                        override fun refuse() = traffic.refuse()
                    },
                ).also { observations.record() }
            }
            admittedNow = outcome == Waiter.WaitOutcome.ADMITTED
            rejected = outcome == Waiter.WaitOutcome.REJECTED
            // Resume from THIS thread only when the recheck above admitted synchronously.
            // `waiter.resumed` is the wrong guard here: a releaser can drain the just-queued
            // waiter and resume it BETWEEN the lock exit and this line, and reading the shared
            // flag then double-resumes the continuation ("Already resumed" ISE — caught by the
            // cancel-racing-admission hammer test on CI). Only the local flag is race-free.
            if (admittedNow) {
                // Same undelivered-handler as GateResumptions: a waiter cancelled between inflight++ and
                // delivery must return the permit or the head permanently loses one capacity slot.
                cont.resume(true) { _, _, _ -> returnUndelivered(waiter.borrowed) }
                return@suspendCancellableCoroutine
            }
            if (rejected) {
                // No permit was taken, so there is nothing to compensate on cancellation.
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                // A queued (un-admitted) waiter just leaves the queue. An ADMITTED waiter's
                // inflight increment is compensated by the tryResume path in release() — the
                // admission and the hand-off race is decided there, never here (both sides run
                // under [lock]/tryResume atomicity, so exactly one compensator fires).
                synchronized(lock) {
                    if (!waiter.resumed && queue.remove(waiter)) traffic.cancelQueued()
                    observations.record()
                }
            }
        }
        return waiter.turn(admitted, admittedNow, clock())
    }

    /** A delivered slot ends: it leaves the live list, is counted, and its permit goes back, unless a hold already gave
     *  it back ([yieldPermit]). */
    internal fun release(slot: Slot, yielded: Boolean = false) {
        if (yielded) {
            synchronized(lock) {
                traffic.release(slot)
                observations.record()
            }
            return
        }
        returnPermit {
            traffic.release(slot)
        }
    }

    /** A held turn gives its permit back while it waits, so a new turn on a full head is admitted (failure-handling
     *  slice 5). The slot stays listed: the turn is still live, only not counted against the limit. */
    internal fun yieldPermit() {
        returnPermit {}
    }

    /** A held turn takes a permit again before it sends: it waits in the queue like any request, and is never refused
     *  for a full queue, since it was admitted once already. */
    internal suspend fun retakePermit() {
        val (toResume, admitted) = synchronized(lock) {
            val drained = drainAdmissibleLocked()
            val now = capacity.admits(inflight) && queue.isEmpty()
            if (now) inflight += 1
            observations.record()
            drained to now
        }
        GateResumptions.resume(toResume, this)
        if (admitted) return
        val turn = awaitTurn(null, allowQueueOverflow = true)
        check(turn != Turn.Refused) { "retake waiter was refused despite bypassing the queue cap" }
    }

    /** A permit whose waiter was cancelled between admission and delivery goes back. It was never a
     *  slot, so nothing is counted and nothing leaves the live list. */
    internal fun returnUndelivered(borrowed: Slot?) {
        if (borrowed != null) borrowed.release() else returnPermit {}
    }

    /** Returning a client handle may free a source loan without freeing the reader's counted permit. */
    private fun sourceAvailable() {
        val toResume = synchronized(lock) { drainAdmissibleLocked().also { observations.record() } }
        GateResumptions.resume(toResume, this)
    }

    private inline fun returnPermit(locked: () -> Unit) {
        val toResume = synchronized(lock) {
            locked()
            inflight -= 1
            drainAdmissibleLocked().also { observations.record() }
        }
        GateResumptions.resume(toResume, this)
    }

    // Head-only FIFO drain when no source loans exist; session-aware scan only when a held source can be borrowed.
    private fun drainAdmissibleLocked(): List<Waiter> {
        val limit = capacity.inflightLimit()
        val admitted = mutableListOf<Waiter>()
        if (sources.isEmpty()) {
            while (queue.isNotEmpty() && capacity.admits(inflight, limit)) {
                val next = queue.removeFirst()
                next.resumed = true
                inflight += 1
                admitted.add(next)
            }
            return admitted
        }
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            val borrowed = resumeSource(next.session)
            if (borrowed == null && !capacity.admits(inflight, limit)) continue
            iterator.remove()
            next.borrowed = borrowed
            // DR-149: the `if (!next.resumed)` guard here was tautological — `resumed` is only ever
            // set on the admittedNow path, which never queues, or by a prior drain, which already
            // removed the waiter, so a QUEUED waiter always has it false. Worse, had it ever been
            // true the else silently dropped the waiter from the queue without resuming it, and
            // that request would hang forever. The flag itself stays: the cancellation hook reads
            // it to decide whether a waiter still owns a queue slot.
            next.resumed = true
            if (borrowed == null) inflight += 1
            admitted.add(next)
        }
        return admitted
    }

    public class Slot internal constructor(
        private val gate: InflightGate,
        private val clock: ElapsedClock,
        private val original: Slot? = null,
        /** How long the gate HELD this request because its command's limit was full, or null when it went straight
         *  in. A pass through an open gate is not waiting, however long the clock says it took: only a request that
         *  sat in the queue has a hold. A borrowed handle reuses a permit already held, so it has none of its own. */
        public val heldMs: Long? = null,
    ) {
        private val released = AtomicBoolean(false)
        private val state: InflightSlotState = original?.state ?: InflightSlotState(clock)
        internal val readingState: InflightSlotState get() = state

        /** A borrowed handle has its own release claim, but shares the source's one live permit. */
        public val resumedSource: Boolean get() = original != null

        /** Stable identity of the one counted permit, shared by every continuation handle. */
        public val countedSlot: Slot get() = original ?: this

        /** Names the turn this slot carries: [session] (the caller's short tag) then [model], or the
         *  model alone when the client sent no session, so two sessions on one model stay two tellable
         *  rows. A compaction keeps its model; [compact] is the flag that marks it. */
        public fun describe(model: String, compact: Boolean, session: String?) {
            state.compact = compact
            state.label = listOfNotNull(session, model).joinToString(" ")
        }

        public fun touch() {
            state.lastTouch.set(clock())
            state.streaming = true
        }

        /** Provider body bytes or a received WebSocket event, never headers or client keep-alives. */
        public fun received() {
            touch()
            state.upstreamBytes?.received()
        }

        /** Registered once when the turn is named, before its upstream drive starts. */
        public fun onReceived(observer: UpstreamBytes) {
            state.upstreamBytes = observer
        }

        /** The turn-owned receipt stamp, kept separate from this slot's watchdog liveness. */
        public fun interface UpstreamBytes {
            /** The existing listed turn's stop identity, not a new id for each borrowed handle. */
            public val turnId: String? get() = null
            public fun received()
        }

        public fun idleForMs(): Long = clock() - state.lastTouch.get()

        /** A raw source round keeps admission and the materialized request heap until it really ends. */
        public fun retain(): Lease = retainSource(null)

        /** The session header identifies a possible continuation before request materialization. */
        public fun retainSource(session: String?): Lease = synchronized(state.ownership) {
            check(!released.get()) { "admission owner already released" }
            state.owners++
            if (session != null) {
                val root = original ?: this
                state.readers.merge(session, 1, Int::plus)
                gate.sources.compute(session) { _, held -> held.orEmpty() - root + root }
            }
            Lease(this, session)
        }

        internal fun resume(session: String): Slot? = synchronized(state.ownership) {
            val root = original ?: this
            val available = session in state.readers && !state.continuation && !state.finalized
            if (!root.released.get() || !available) {
                null
            } else {
                state.owners++
                state.continuation = true
                Slot(gate, clock, root)
            }
        }

        public class Lease internal constructor(private val slot: Slot, private val session: String?) {
            private val released = AtomicBoolean(false)

            public fun release() {
                if (released.compareAndSet(false, true)) slot.releaseOwner(session)
            }
        }

        public fun release() {
            if (released.compareAndSet(false, true)) releaseOwner(continuation = resumedSource)
        }

        /** Gives the permit back while the turn holds for its cause to lift (failure-handling slice 5): the head admits
         *  another turn in its place, and this one takes a permit again with [retakePermit] before it sends. A slot
         *  released while it holds no permit returns none. */
        public fun yieldPermit() {
            val root = original ?: this
            val shouldYield = synchronized(root.state.ownership) { !released.get() && root.state.markYielded() }
            if (shouldYield) gate.yieldPermit()
        }

        /** Takes a permit again after a hold, waiting its turn in the gate's queue. */
        public suspend fun retakePermit() {
            val root = original ?: this
            root.state.retakePermit(
                object : RetakePermitOps {
                    override suspend fun acquire() = gate.retakePermit()
                    override fun refund() = gate.returnUndelivered(null)
                },
            )
        }

        private fun releaseOwner(session: String? = null, continuation: Boolean = false) {
            val root = original ?: this
            val yielded = synchronized(root.state.ownership) {
                if (session != null && root.state.endReader(session)) {
                    gate.sources.computeIfPresent(session) { _, held -> (held - root).ifEmpty { null } }
                }
                if (continuation) root.state.continuation = false
                root.state.owners--
                if (root.state.owners == 0) root.state.finalizePermit() else null
            }
            if (yielded != null) {
                gate.release(root, yielded = yielded)
                root.state.drainOnRelease()
            } else {
                gate.sourceAvailable()
            }
        }

        /** V4-165: [end] runs once, when this slot is released — or now, if it already was. The
         *  slot is the one object whose release already means "this turn is over" on every path
         *  (a detached compaction drive takes it along), so a turn's end is heard here rather than
         *  re-derived at each exit. A registration racing the release still runs exactly once: each
         *  entry is polled off the queue by whichever drain reaches it first. */
        public fun onRelease(end: TurnEnd) {
            state.onRelease.add(end)
            if (state.finalized) state.drainOnRelease()
        }
    }
}
