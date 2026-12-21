// NEW: split from DesktopSession — the lifecycle state machine for session start/teardown.
package splice.provider.antigravity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.future.asCompletableFuture
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.HandledFailures
import splice.provider.antigravity.hooks.AcpSessionHooks
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

// why: bounds JVM shutdown hook waiting for an in-flight open/teardown so a wedged cleanup cannot hang exit forever.
private const val SHUTDOWN_SETTLE_MS = 2_000L

/** Coordinates session startup (`hooks.opened`), teardown (`hooks.ended`), and record/inbox cleanup in one atomic
 *  state machine so shutdown can never emit `SESSION_END` without `SESSION_START`, emit `END` before `START`, return
 *  from a JVM shutdown hook while startup or teardown cleanup is still in flight (up to [settleMs]), or fire `END`
 *  twice. */
internal class SessionLifecycleGate(
    private val hooks: AcpSessionHooks,
    private val settleMs: Long = SHUTDOWN_SETTLE_MS,
) {
    private sealed class State {
        data object Pending : State()
        class Opening(val owner: Thread, val settled: CompletableDeferred<Unit>) : State()
        data class Opened(val parts: DesktopParts) : State()
        class Closing(private val owner: Thread, val settled: CompletableDeferred<Unit>) : State() {
            fun pending(): Deferred<Unit>? = settled.takeUnless { Thread.currentThread() === owner }
        }
        data object Closed : State()
    }

    private val state = AtomicReference<State>(State.Pending)

    fun open(built: DesktopParts, resolvedId: String, fresh: Boolean): Boolean {
        val opening = State.Opening(Thread.currentThread(), CompletableDeferred())
        if (!state.compareAndSet(State.Pending, opening)) {
            cleanup(built)
            return false
        }
        var started = false
        var stayedOpen = false
        try {
            built.record.write(busy = false)
            if (state.get() === opening) {
                hooks.opened(resolvedId, built.look.cwd, fresh = fresh)
                started = true
            }
        } finally {
            try {
                if (!started) {
                    cleanup(built)
                } else if (state.compareAndSet(opening, State.Opened(built))) {
                    stayedOpen = true
                } else {
                    teardown(built)
                }
            } finally {
                if (!stayedOpen) state.set(State.Closed)
                opening.settled.complete(Unit)
            }
        }
        return stayedOpen
    }

    /** JVM hooks and synchronous hook callbacks must return on their own thread. */
    fun close() {
        val pending = beginClose() ?: return
        try {
            pending.asCompletableFuture().get(settleMs, TimeUnit.MILLISECONDS)
        } catch (failure: InterruptedException) {
            HandledFailures.record("antigravity.desktop_session.settle_interrupted", failure)
        } catch (failure: TimeoutException) {
            HandledFailures.record("antigravity.desktop_session.settle_timeout", failure)
        }
    }

    /** The session loop can suspend without blocking a worker or cancelling the owner's completion. */
    suspend fun closeAndJoin() {
        val pending = beginClose() ?: return
        withTimeoutOrNull(settleMs) { pending.await() }
    }

    private tailrec fun beginClose(): Deferred<Unit>? = when (val current = state.get()) {
        State.Pending -> if (state.compareAndSet(current, State.Closed)) null else beginClose()
        is State.Opening -> {
            val closing = State.Closing(current.owner, current.settled)
            if (state.compareAndSet(current, closing)) closing.pending() else beginClose()
        }
        is State.Closing -> current.pending()
        is State.Opened -> if (finishOpened(current)) null else beginClose()
        State.Closed -> null
    }

    private fun finishOpened(current: State.Opened): Boolean {
        val closing = State.Closing(Thread.currentThread(), CompletableDeferred())
        if (!state.compareAndSet(current, closing)) return false
        try {
            teardown(current.parts)
        } finally {
            state.set(State.Closed)
            closing.settled.complete(Unit)
        }
        return true
    }

    private fun cleanup(current: DesktopParts) {
        current.record.remove()
        current.peerInbox?.close()
    }

    private fun teardown(current: DesktopParts) {
        cleanup(current)
        hooks.ended(current.frames.sessionId)
    }
}
