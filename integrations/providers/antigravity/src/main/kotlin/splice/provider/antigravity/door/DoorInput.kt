package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.util.UUID

/** A signed message travels through the gateway's existing response. The caller retains the outbox.
 * This port follows a turn across HTTP tool callbacks. Only the ACP reader claims its input. */
public class DoorInput internal constructor(internal val session: String) {
    private val lock = Any()
    private var open = true

    // Already accepted by the journal. Keep each unread claim until the single reader takes
    // it or the owner ends. An occupied reader is never proof that another message missed.
    private val pending = linkedMapOf<String, Delivery>()
    private var urgent: String? = null
    private var submitted: Delivery? = null
    private var wake = CompletableDeferred<Unit>()

    private var generation = UUID.randomUUID().toString()

    // A session-only signature cannot authorize cancelling a replacement behind
    // a paused Desktop request. A turn-specific signature still sees the live turn.
    private var pausedTurn: String? = null
    public val legacyTurn: String? get() = synchronized(lock) { (pausedTurn ?: generation).takeIf { open } }
    internal fun pause() = synchronized(lock) { pausedTurn = generation }
    internal fun resume() = synchronized(lock) { pausedTurn = null }

    /** Opaque cancellation target. A delayed press may still queue its words, but cannot stop a successor. */
    public val turn: String? get() = synchronized(lock) { generation.takeIf { open } }

    public fun offer(
        id: String,
        text: String,
        now: Boolean,
        turn: String,
        receipt: DoorInputReceipt,
    ): DoorInputEffect? = synchronized(lock) {
        if (!open) return null
        if (id in pending || submitted?.id == id) return null
        pending[id] = Delivery(id, text, receipt, turn.takeIf { now })
        priority(id, now, turn)
    }

    /** A repeated press can upgrade only a pending message. It cannot interrupt its own answer. */
    public fun hurry(id: String, turn: String, pinned: Boolean): DoorInputEffect? = synchronized(lock) {
        when (id) {
            in pending -> priority(id, true, pending.getValue(id).forceTarget(turn, pinned))
            submitted?.id -> DoorInputEffect.CLAIMED
            else -> null
        }
    }

    private fun priority(id: String, now: Boolean, turn: String): DoorInputEffect {
        // One interruption belongs to one generation. A late press cannot retarget its successor.
        if (urgent != null) return if (urgent == id) DoorInputEffect.NOW else DoorInputEffect.NEXT
        if (now && generation == turn) {
            urgent = id
            wake.complete(Unit)
            return DoorInputEffect.NOW
        }
        return DoorInputEffect.NEXT
    }

    /** The caller may withdraw only input the sole ACP reader hasn't claimed yet. */
    public fun withdraw(id: String): Boolean {
        val message = synchronized(lock) {
            if (urgent == id) null else pending.remove(id)
        } ?: return false
        message.receipt(DoorInputResult.MISSED)
        return true
    }

    public fun owns(id: String): Boolean = synchronized(lock) {
        id in pending || submitted?.id == id
    }

    /** An offer can still hold this port after leaving the engine lock. Close admission
     * atomically only if the paused generation has no pending or claimed correction. */
    internal fun sealPaused(): Boolean = synchronized(lock) {
        if (!open || generation != pausedTurn) return false
        if (pending.isNotEmpty() || submitted != null) return false
        open = false
        true
    }

    internal fun interrupt(): CompletableDeferred<Unit> = synchronized(lock) { wake }

    internal suspend fun awaitForce(returning: CompletableDeferred<Unit>): Boolean = select {
        returning.onAwait { false }
        interrupt().onAwait { true }
    }

    internal fun claim(): String? = synchronized(lock) {
        val id = urgent ?: pending.keys.firstOrNull() ?: return null
        val message = pending.remove(id) ?: return null
        urgent = null
        submitted = message
        generation = UUID.randomUUID().toString()
        wake = CompletableDeferred()
        message.text
    }

    internal fun settle(result: DoorInputResult) {
        val delivery = synchronized(lock) { submitted.also { submitted = null } }
        delivery?.receipt?.invoke(result)
    }

    internal fun close() {
        val unread = synchronized(lock) {
            open = false
            urgent = null
            pending.values.toList().also { pending.clear() }
        }
        try {
            settle(DoorInputResult.UNKNOWN)
        } finally {
            unread.forEach { message ->
                HandledFailures.recordResult(
                    Cancellables.runCatchingBestEffort { message.receipt(DoorInputResult.MISSED) },
                    "antigravity.door_session.close_input",
                )
            }
        }
    }

    private class Delivery(
        val id: String,
        val text: String,
        val receipt: DoorInputReceipt,
        private var firstForce: String?,
    ) {
        // A session-only retry has no new turn authority. Only a turn-specific signature can retarget it.
        fun forceTarget(turn: String, pinned: Boolean): String {
            val original = firstForce ?: turn.also { firstForce = it }
            return if (pinned) turn else original
        }
    }
}

/** Scheduling outcome only. Provider delivery still requires its receipt. */
public enum class DoorInputEffect { NEXT, NOW, CLAIMED }

/** An ACP acknowledgement, a proven non-send, or loss of proof after a write. */
public enum class DoorInputResult { ENTERED, MISSED, UNKNOWN }

public fun interface DoorInputReceipt {
    public operator fun invoke(result: DoorInputResult)
}
