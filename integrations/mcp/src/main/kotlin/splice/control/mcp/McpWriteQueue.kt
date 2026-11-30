package splice.control.mcp

import kotlinx.coroutines.CompletableDeferred
import splice.control.mcp.observation.McpPerfInvocation
import splice.control.mcp.observation.McpPerfObservations
import splice.core.util.HandledFailures
import splice.core.util.MonoClock
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class McpWrite(
    val target: McpWriteTarget,
    val bytes: Long,
    val requestId: Long?,
    val serverRequestId: Long?,
    val observations: McpPerfInvocation? = null,
) {
    val retainedAt = MonoClock.nowMs()
    var queuedAt = retainedAt
    var encoded: String? = null
    val completed = CompletableDeferred<Boolean>()
    var terminal = false
    var deadline: ScheduledFuture<*>? = null
}

internal fun interface McpWritePermitted {
    operator fun invoke(delivery: McpWrite): Boolean
}

internal fun interface McpWriteResolved {
    operator fun invoke(delivery: McpWrite, delivered: Boolean): Boolean
}

internal fun interface McpWriteRejected {
    operator fun invoke(delivery: McpWrite)
}

/** Publishes a wire outcome that became unknown after this write entered the bounded executor. */
internal fun interface McpWriteFailed {
    operator fun invoke(delivery: McpWrite, reason: String): Boolean
}

internal fun interface McpWriteAvailable {
    operator fun invoke()
}

/** Owns the bounded writer executor and signals each released stdin slot to retained reverse replies. */
internal class McpWriteQueue(
    name: String,
    private val permitted: McpWritePermitted,
    private val resolved: McpWriteResolved,
    private val failed: McpWriteFailed,
    private val rejected: McpWriteRejected,
    private val available: McpWriteAvailable,
) {
    private val executor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(WRITE_QUEUE_CAPACITY),
        { task ->
            Executors.defaultThreadFactory().newThread(task).apply {
                this.name = "mcp-host-write-$name"
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun offer(delivery: McpWrite): Boolean = try {
        delivery.queuedAt = MonoClock.nowMs()
        delivery.observations?.phase(
            mapOf(
                "tool_admission_depth" to executor.queue.size.toDouble(),
                "tool_admission_capacity" to WRITE_QUEUE_CAPACITY.toDouble(),
                "tool_buffered_bytes" to delivery.bytes.toDouble(),
            ),
        )
        executor.execute { write(delivery) }
        true
    } catch (failure: RejectedExecutionException) {
        HandledFailures.record("mcp.write_queue.offer", failure)
        rejected(delivery)
        false
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun write(delivery: McpWrite) {
        delivery.observations?.phase(mapOf("tool_queue_ms" to McpPerfObservations.elapsed(delivery.queuedAt)))
        try {
            resolved(delivery, writeToPipe(delivery))
        } catch (failure: IOException) {
            failed(delivery, "write failed: ${failure.message}")
        } finally {
            available()
        }
    }

    private fun writeToPipe(delivery: McpWrite): Boolean = synchronized(delivery.target.ioLock) {
        if (!permitted(delivery)) return@synchronized false
        val encoded = delivery.encoded ?: return@synchronized false
        delivery.target.output.write(encoded)
        delivery.target.output.newLine()
        delivery.target.output.flush()
        delivery.observations?.sent()
        true
    }
}
