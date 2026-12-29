// NEW: retained readers and continuation handles share one permit's ownership and live reading. The gate's live
// limit sits beside it, moved out of InflightGate.kt unchanged, so the gate file declares the gate alone.
package splice.upstream.retry

import kotlinx.coroutines.CompletableDeferred
import splice.core.head.GatePhase
import splice.core.head.GateSlot
import splice.core.util.ElapsedClock
import splice.upstream.TurnEnd
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

internal enum class PermitState {
    ACTIVE,
    YIELDED,
    REACQUIRING,
    FINALIZED,
}

internal sealed class RetakeAction {
    data object Acquire : RetakeAction()
    data class Wait(val pending: CompletableDeferred<Unit>) : RetakeAction()
}

internal interface RetakePermitOps {
    suspend fun acquire()
    fun refund()
    fun afterAcquired() {}
}

internal class InflightSlotState(clock: ElapsedClock) {
    val ownership = Any()
    var owners = 1

    /** How many readers each session still has on this permit; a session with none is not listed. */
    val readers = HashMap<String, Int>()
    var continuation = false
    private var permitState = PermitState.ACTIVE
    private var reacquire: CompletableDeferred<Unit>? = null

    @Volatile var finalized = false

    val admittedAt = clock()
    val lastTouch = AtomicLong(admittedAt)
    val onRelease = ConcurrentLinkedQueue<TurnEnd>()

    @Volatile var upstreamBytes: InflightGate.Slot.UpstreamBytes? = null

    @Volatile var label: String = "req"

    @Volatile var compact: Boolean = false

    @Volatile var streaming: Boolean = false

    /** Caller holds [ownership]. Ends one reader of [session]; true when that session has none left on this permit. */
    fun endReader(session: String): Boolean =
        readers.computeIfPresent(session) { _, count -> (count - 1).takeIf { it > 0 } } == null

    /** Caller holds [ownership]. Moves an active permit to yielded; returns false if already yielded or finalized. */
    fun markYielded(): Boolean {
        if (permitState != PermitState.ACTIVE) return false
        permitState = PermitState.YIELDED
        return true
    }

    /** Executes one permit retake attempt, coordinating concurrent callers and refunding if finalized mid-wait. */
    suspend fun retakePermit(ops: RetakePermitOps) {
        while (true) {
            when (val action = beginRetake() ?: return) {
                is RetakeAction.Wait -> action.pending.await()
                RetakeAction.Acquire -> {
                    completeRetake(ops)
                    return
                }
            }
        }
    }

    private suspend fun completeRetake(ops: RetakePermitOps) {
        var acquired = false
        try {
            ops.acquire()
            acquired = true
            ops.afterAcquired()
        } finally {
            val (mustRefund, pending) = finishRetake(acquired)
            try {
                if (mustRefund) ops.refund()
            } finally {
                pending.complete(Unit)
            }
        }
    }

    /** Claims the single retake attempt for a yielded permit, waits on an active attempt, or skips if done. */
    private fun beginRetake(): RetakeAction? = synchronized(ownership) {
        when (permitState) {
            PermitState.ACTIVE, PermitState.FINALIZED -> null
            PermitState.YIELDED -> {
                permitState = PermitState.REACQUIRING
                reacquire = CompletableDeferred()
                RetakeAction.Acquire
            }
            PermitState.REACQUIRING -> RetakeAction.Wait(checkNotNull(reacquire))
        }
    }

    /** Finishes the active retake attempt. Returns whether the caller must refund an acquired permit. */
    private fun finishRetake(acquired: Boolean): Pair<Boolean, CompletableDeferred<Unit>> = synchronized(ownership) {
        val pending = checkNotNull(reacquire)
        reacquire = null
        val refund = when (permitState) {
            PermitState.REACQUIRING -> {
                permitState = if (acquired) PermitState.ACTIVE else PermitState.YIELDED
                false
            }
            PermitState.FINALIZED -> acquired
            PermitState.ACTIVE, PermitState.YIELDED -> error("unexpected permit state during retake: $permitState")
        }
        refund to pending
    }

    /** Caller holds [ownership] when the last owner exits. Returns true if the gate must NOT decrement inflight. */
    fun finalizePermit(): Boolean {
        val skipGateReturn = permitState != PermitState.ACTIVE
        permitState = PermitState.FINALIZED
        finalized = true
        return skipGateReturn
    }

    fun reading(now: Long): GateSlot = GateSlot(
        label = label,
        compact = compact,
        phase = if (streaming) GatePhase.STREAMING else GatePhase.CONNECT,
        ageMs = now - admittedAt,
        idleMs = now - lastTouch.get(),
        turnId = upstreamBytes?.turnId,
    )

    fun drainOnRelease() {
        generateSequence { onRelease.poll() }.forEach { it.ended() }
    }
}

/**
 * A concurrency limit READ FRESH at every admission decision, never captured at construction.
 *
 * That freshness is the port's entire reason to exist and the reason kotlinx `Semaphore` is banned
 * in [InflightGate]: a live `PATCH` of `maxInflight` must change the next admission without a head
 * restart, and a semaphore cannot hot-resize. `0` means unlimited, the same convention for both
 * limits.
 *
 * Distinct from a GAUGE (`ControlServer.failedHeads`), which is also `() -> Int` but reports what
 * IS rather than bounding what may happen next.
 */
public fun interface LiveLimit {
    public operator fun invoke(): Int
}
