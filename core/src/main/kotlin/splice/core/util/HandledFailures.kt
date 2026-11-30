package splice.core.util

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

private const val MAX_RECENT_RECORDS = 256

/**
 * One safely rendered handled failure recorded by [HandledFailures].
 *
 * [detail] comes exclusively from [SafeFailureText.render] and [site] from [SafeFailureText.site],
 * so no raw credential or file bytes can enter diagnostics or the in-memory ring buffer.
 */
public data class HandledFailureRecord(
    public val operation: String,
    public val detail: String,
    public val site: String,
    public val timestampMs: Long,
)

/**
 * Process-wide structured reporting for legitimately handled, best-effort, cleanup, or fallback
 * failures. Every call records a bounded, safely rendered [HandledFailureRecord], increments the
 * total counter, and emits one diagnostic line to [LogSink].
 *
 * Cooperative cancellation ([CancellationException]) and fatal JVM [Error]s are never swallowed:
 * they are rethrown immediately. An [InterruptedException] restores the thread's interrupt flag
 * before recording.
 */
public object HandledFailures {
    private val lock = Any()
    private val recentBuffer = ArrayDeque<HandledFailureRecord>(MAX_RECENT_RECORDS)
    private val counter = AtomicLong(0L)

    /**
     * Record a handled [failure] for [operation] and emit a safely rendered diagnostic line to [log].
     * Rethrows [CancellationException] and [Error]; restores the thread interrupt flag on
     * [InterruptedException].
     */
    public fun record(
        operation: String,
        failure: Throwable,
        log: LogSink = LogSink(DaemonLog::write),
    ): HandledFailureRecord {
        if (failure is CancellationException) throw failure
        if (failure is Error) throw failure
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        require(operation.isNotBlank()) { "HandledFailures.record requires a non-blank operation" }
        val record = HandledFailureRecord(
            operation = operation,
            detail = SafeFailureText.render(failure),
            site = SafeFailureText.site(failure),
            timestampMs = System.currentTimeMillis(),
        )
        synchronized(lock) {
            if (recentBuffer.size >= MAX_RECENT_RECORDS) {
                recentBuffer.removeFirst()
            }
            recentBuffer.addLast(record)
        }
        counter.incrementAndGet()
        log("[handled-failure] ${record.operation}: ${record.detail}${record.site}")
        return record
    }

    /**
     * Record the failure carried by [result], if any, for [operation] and log it through [log].
     * Does nothing when [result] succeeded.
     */
    public fun recordResult(
        result: Result<*>,
        operation: String,
        log: LogSink = LogSink(DaemonLog::write),
    ) {
        val failure = result.exceptionOrNull() ?: return
        record(operation, failure, log)
    }

    /** Total number of handled failures recorded since process start or the last [clearForTests]. */
    public fun totalCount(): Long = counter.get()

    /** Snapshot of up to the most recent 256 handled failures, oldest first. */
    public fun recent(): List<HandledFailureRecord> = synchronized(lock) {
        recentBuffer.toList()
    }

    /** Clear recorded history and reset the total counter for deterministic unit tests. */
    public fun clearForTests() {
        synchronized(lock) {
            recentBuffer.clear()
        }
        counter.set(0L)
    }
}
