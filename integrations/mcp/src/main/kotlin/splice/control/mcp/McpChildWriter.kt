package splice.control.mcp

import kotlinx.serialization.json.JsonObject
import splice.control.mcp.observation.McpPerfInvocation
import splice.control.mcp.observation.McpPerfObservations
import splice.core.util.JsonWire
import java.io.BufferedWriter
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.time.Duration

// why: 64 slots bound per-direction exchange tracking when a child stops consuming stdin.
internal const val WRITE_QUEUE_CAPACITY = 64

// why: one MiB caps encoded writes retained while a child is not consuming stdin.
internal const val MAX_QUEUED_WRITE_BYTES = 1024L * 1024L

// why: reverse replies share the write ceiling so they cannot wait outside its byte bound.
internal const val MAX_RETAINED_REPLY_BYTES = MAX_QUEUED_WRITE_BYTES

// why: supported Linux/macOS runtimes add one newline byte to each JSON-RPC line.
private const val WRITE_LINE_BYTES = 1L

// why: a single quarter-second wakeup recovers capacity races without retaining a timer per reverse reply.
internal const val HOSTED_REPLY_RETRY_MS = 250L

private data class McpWriteAddress(val request: Long? = null, val serverRequest: Long? = null)

/** One child/stdin generation, carrying its own short-lived retirement fence. */
internal data class McpWriteTarget(
    val child: Process,
    val output: BufferedWriter,
) {
    val ioLock = Any()
    var sealed = false
    var retired = false
}

internal fun interface McpWriteTargetSource {
    operator fun invoke(expected: Process?): McpWriteTarget?
}

/** Publishes one exact transport failure before its accepted write wakes, and returns its asynchronous reaper. */
internal fun interface McpWriteFailure {
    operator fun invoke(child: Process, reason: String): McpWriteFailureDrain?
}

/** Stops and reaps a failure that was already synchronously fenced and published. */
internal fun interface McpWriteFailureDrain {
    operator fun invoke()
}

internal fun interface McpFenceHeld {
    operator fun invoke(target: McpWriteTarget): Boolean
}

internal fun interface McpSettled {
    operator fun invoke(id: Long)
}

internal fun interface McpFenceAction<T> {
    operator fun invoke(): T
}

/** Publication and late reverse-work admission share the same accounting monitor. */
internal class McpFenceExecutor<L : Any>(private val lock: L, private val held: McpFenceHeld) {
    fun <T> whileHeld(target: McpWriteTarget, action: McpFenceAction<T>): T? = synchronized(lock) {
        if (held(target)) action() else null
    }
}

/** The exact generation a replacement sealed, which can reopen only while it is still live and sealed. */
internal class McpReplacementFence(
    private val writer: McpChildWriter,
    private val target: McpWriteTarget,
) {
    fun held(): Boolean = writer.fenceHeld(target)

    fun <T> whileHeld(action: McpFenceAction<T>): T? = writer.publication.whileHeld(target, action)

    fun reopen(): Boolean = writer.reopen(target)
}

/** Bounded writes and their accounting share one generation fence, so retirement cannot strand a pending call. */
internal class McpChildWriter(
    name: String,
    private val codec: JsonRpcCodec,
    private val target: McpWriteTargetSource,
    private val failed: McpWriteFailure,
) {
    /** Protects generation state and wire accounting only. It never covers a pipe write. */
    private val accountingLock = Any()
    private val requests = HashMap<Long, McpWriteTarget>()
    private val serverRequests = HashMap<Long, McpWriteTarget>()
    private val writesInFlight = Collections.newSetFromMap(IdentityHashMap<McpWrite, Boolean>())
    internal val failures = McpWriteFailures(name, failed)
    private var closed = false
    private val accepting = McpWriteTargetAcceptance { selected ->
        !closed && !selected.retired && !selected.sealed
    }
    private val admission = McpWriteAdmission(
        accountingLock,
        requests,
        writesInFlight,
        accepting,
    )
    private val reverseReplies = McpReverseReplies(
        accountingLock,
        McpReverseReplyHeld { requestId, selected ->
            !closed && !selected.retired && selected.child.isAlive && serverRequests[requestId] === selected
        },
        McpReverseReplyAttempt { reply ->
            val delivery = admission.reserve(reply.target, reply.bytes, null, reply.requestId)
            if (delivery == null) {
                false
            } else {
                delivery.encoded = reply.encoded
                queue(delivery, reply.budget)
            }
        },
        failures,
    )
    private val permitted = McpWritePermitted { delivery ->
        synchronized(accountingLock) { !delivery.terminal && accepting(delivery.target) }
    }
    private val writes = McpWriteQueue(
        name,
        permitted,
        McpWriteResolved(::resolve),
        McpWriteFailed(::failedAccepted),
        McpWriteRejected { delivery -> resolve(delivery, delivered = false, unqueued = true) },
        McpWriteAvailable(reverseReplies::retry),
    )

    val unsettled: List<Long>
        get() = synchronized(accountingLock) { (requests.keys + serverRequests.keys).toList() }

    /** Atomically stops new work on a quiet generation before replacement commits. */
    fun seal(selected: McpWriteTarget): Boolean = synchronized(accountingLock) {
        if (closed || !selected.child.isAlive) return@synchronized false
        if (selected.retired || selected.sealed) return@synchronized false
        val unsettled = requests.values.any { it === selected } || serverRequests.values.any { it === selected }
        if (unsettled || writesInFlight.any { it.target === selected }) {
            false
        } else {
            selected.sealed = true
            true
        }
    }

    /** A failed replacement may reopen only the same live generation that its fence still owns. */
    fun reopen(selected: McpWriteTarget): Boolean = synchronized(accountingLock) {
        val reopen = selected.sealed && !selected.retired && selected.child.isAlive
        if (reopen) selected.sealed = false
        reopen
    }

    internal val fenceHeld = McpFenceHeld { selected ->
        synchronized(accountingLock) {
            !closed && selected.sealed && !selected.retired && selected.child.isAlive
        }
    }
    internal val publication = McpFenceExecutor(accountingLock, fenceHeld)

    /** Terminal retirement rejects late registrations and completes waiters, but preserves unknown wire charges. */
    fun retire(selected: McpWriteTarget): Boolean {
        var retiredNow = false
        val cancelled = synchronized(accountingLock) {
            if (selected.retired) {
                emptyList()
            } else {
                retiredNow = true
                selected.retired = true
                selected.sealed = false
                writesInFlight.filter { it.target === selected }
            }
        }
        cancelled.forEach { resolve(it, false) }
        return retiredNow
    }

    /** A confirmed child exit is the only point that clears its unknown wire charges and retained replies. */
    fun exited(selected: McpWriteTarget) {
        synchronized(accountingLock) {
            requests.entries.removeIf { it.value === selected }
            serverRequests.entries.removeIf { it.value === selected }
        }
        reverseReplies.exited(selected)
    }

    internal val settled = McpSettled { id ->
        synchronized(accountingLock) { requests.remove(id) }
    }

    /** Late reverse work invalidates a quiet replacement fence without killing the still-owned incumbent. */
    fun retain(requestId: Long, child: Process): Boolean {
        val selected = target(child) ?: return false
        return synchronized(accountingLock) {
            val live = !closed && !selected.retired && child.isAlive
            val available = live && serverRequests.size < WRITE_QUEUE_CAPACITY
            if (available) {
                selected.sealed = false
                serverRequests[requestId] = selected
            }
            available
        }
    }

    suspend fun request(
        msg: JsonObject,
        requestId: Long,
        expected: Process,
        budget: Duration,
        observations: McpPerfInvocation? = null,
    ): Boolean = submit(
        msg,
        McpWriteAddress(request = requestId),
        expected,
        budget,
        observations,
    )?.completed?.await() ?: false

    suspend fun notify(msg: JsonObject, expected: Process? = null, budget: Duration): Boolean =
        submit(msg, McpWriteAddress(), expected, budget)?.completed?.await() ?: false

    /** Queues a notification without waiting for the child to read it; false when it was refused unsent. An accepted
     *  one either reaches the child or fails this whole generation. */
    fun post(msg: JsonObject, expected: Process, budget: Duration): Boolean =
        submit(msg, McpWriteAddress(), expected, budget) != null

    /** A known unqueued reply stays retained for this exact live generation until a later stdin slot accepts it. */
    fun reply(msg: JsonObject, requestId: Long, child: Process, budget: Duration): Boolean {
        if (submit(msg, McpWriteAddress(serverRequest = requestId), child, budget) != null) return true
        val selected = target(child) ?: return false
        return reverseReplies.retain(
            McpReverseReply(
                requestId,
                selected,
                codec.encode(msg),
                JsonWire.byteSize(msg) + WRITE_LINE_BYTES,
                budget,
            ),
        )
    }

    fun close() {
        val cancelled = synchronized(accountingLock) {
            closed = true
            writesInFlight.toList()
        }
        cancelled.forEach { resolve(it, false) }
        reverseReplies.close()
        writes.close()
        failures.close()
    }

    private fun submit(
        msg: JsonObject,
        address: McpWriteAddress,
        expected: Process?,
        budget: Duration,
        observations: McpPerfInvocation? = null,
    ): McpWrite? {
        val selected = target(expected) ?: return null
        val bytes = JsonWire.byteSize(msg) + WRITE_LINE_BYTES
        val delivery = admission.reserve(
            selected,
            bytes,
            address.request,
            address.serverRequest,
            observations,
        ) ?: return null
        delivery.encoded = codec.encode(msg)
        return delivery.takeIf { queue(it, budget) }
    }

    private fun queue(delivery: McpWrite, budget: Duration): Boolean {
        if (!writes.offer(delivery)) return false
        val deadline = failures.schedule(
            budget,
            McpWriteExpired { failedAccepted(delivery, "write deadline exceeded") },
        )
        if (deadline == null) {
            failedAccepted(delivery, "writer closed before delivery")
        } else {
            synchronized(accountingLock) {
                delivery.deadline = deadline
                if (delivery.terminal) deadline.cancel(false)
            }
        }
        return true
    }

    /** An accepted write whose wire outcome is unknown fences the host before its waiter may resume. */
    private fun failedAccepted(write: McpWrite, reason: String): Boolean {
        if (!admission.claimTerminal(write)) return false
        failures.publish(write.target.child, reason)
        finish(write, delivered = false)
        return true
    }

    /** An unqueued executor refusal releases only work that never reached the child. */
    private fun resolve(write: McpWrite, delivered: Boolean, unqueued: Boolean = false): Boolean {
        if (!admission.claimTerminal(write)) return false
        finish(write, delivered, unqueued)
        return true
    }

    /** Accounting is released before its waiter wakes. Unknown request charges remain until settlement or exact exit. */
    private fun finish(write: McpWrite, delivered: Boolean, unqueued: Boolean = false) {
        synchronized(accountingLock) {
            write.deadline?.cancel(false)
            admission.release(write)
            if (unqueued) write.requestId?.let(requests::remove)
            if (delivered) write.serverRequestId?.let(serverRequests::remove)
        }
        write.observations?.phase(
            mapOf(
                "tool_buffered_bytes" to 0.0,
                "tool_buffered_ms" to McpPerfObservations.elapsed(write.retainedAt),
            ),
        )
        write.completed.complete(delivered)
    }
}
