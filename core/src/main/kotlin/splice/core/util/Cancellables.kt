// NEW: the codebase's best-effort-operation combinators and structured handled-failure recorder.
// Config reads, symlink writes, frame parsing and auth-file loads are all "try, fall back if it
// fails" operations, and their real failure modes are I/O errors and malformed data — NOT arbitrary
// Throwables. Catching those concrete types (never a broad `Exception`/`Throwable`) is what keeps
// the code honest under detekt's TooGenericExceptionCaught AND structured concurrency:
// CancellationException is an IllegalStateException, which is deliberately NOT caught here, so a
// cancelled coroutine propagates instead of turning into a zombie stream.
//
// `HandledFailureRecord` and `HandledFailures` live beside `Cancellables` here so every caught
// fallback, cleanup, or best-effort Result failure is recorded and logged safely through
// SafeFailureText rather than silently dropped.
package splice.core.util

import java.io.IOException
import java.io.UncheckedIOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

// why: cap the in-memory handled-failure ring buffer to 256 recent records so diagnostics stay
// bounded regardless of process uptime while totalCount() tracks the full lifetime total.
private const val MAX_RECENT_RECORDS = 256

public object Cancellables {

    /**
     * Run [block] as a best-effort local operation, capturing its expected failure modes — I/O and
     * (de)serialization, whose SerializationException is an [IllegalArgumentException] — as [Result].
     * Anything else (including coroutine cancellation) propagates.
     * Compose at the call site with [HandledFailures.recordResult] or `.onFailure { ... }` before
     * `.getOrNull()` / `.getOrDefault(x)` / `.getOrElse { e -> … }`.
     * V4-284: I/O includes [UncheckedIOException], what a lazy `Files.list` throws when an entry cannot
     * be read partway through; it escaped here, and a listing that failed mid-read answered a landed
     * console write with a 500 and stopped the daemon's start.
     */
    public inline fun <R> runCatchingCancellable(block: () -> R): Result<R> =
        try {
            Result.success(block())
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: UncheckedIOException) {
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        }

    /**
     * The CLEANUP-path variant (DR-93 redo): best-effort teardown in a finally — flushing or
     * closing a possibly-dead client socket. Widens [runCatchingCancellable] by
     * [IllegalStateException], because a closed write channel throws exactly that, and inside a
     * finally the escape REPLACES the in-flight CancellationException or the turn's real failure.
     * CancellationException (an IllegalStateException subtype) still propagates via the explicit
     * guard — cleanup runs inside the cancelled coroutine's own unwind, and eating it would
     * zombie the cancellation. Capture-then-classify rather than catch clauses: the subtype
     * relation forces a supertype catch with an `is` guard, and that clause shape is detekt's
     * InstanceOfCheckForException (a rethrow-only pre-clause is RethrowCaughtException). The raw
     * runCatching passes kt-no-runcatching-in-coroutine because this function rethrows the
     * cancellation it captured, and everything outside the cleanup set — cancellation first,
     * then Errors and the rest — is rethrown unchanged.
     */
    public inline fun <R> runCatchingCleanup(block: () -> R): Result<R> {
        val attempt = runCatching(block)
        val failure = attempt.exceptionOrNull() ?: return attempt
        if (failure is CancellationException) throw failure
        val cleanupFailure = failure is IOException || failure is UncheckedIOException ||
            failure is IllegalArgumentException || failure is IllegalStateException
        if (!cleanupFailure) throw failure
        return attempt
    }

    /**
     * The best-effort form (V4-118): for a step whose outcome is ALREADY committed — a
     * post-persist mint, a login-end finalizer — where every non-cancellation, non-Error
     * throwable must be REPORTED and the caller must stand, never rethrow (the RETRY DEFAULT IS
     * TOTAL law in miniature). Capture-then-classify rather than catch clauses: raw [runCatching]
     * takes every Throwable, then cancellation is rethrown so a cancelled coroutine still unwinds
     * and an Error is rethrown so a fatal invariant break still reaches the thread's handler;
     * everything else — including an [IllegalStateException] that [runCatchingCancellable] lets
     * escape — is handed back as a [Result] for the caller to report.
     */
    public inline fun <R> runCatchingBestEffort(block: () -> R): Result<R> {
        val attempt = runCatching(block)
        val failure = attempt.exceptionOrNull() ?: return attempt
        if (failure is CancellationException) throw failure
        if (failure is Error) throw failure
        return attempt
    }

    /**
     * Always run [cleanup], then rethrow the original failure, including cancellation and Errors.
     * A later failure is suppressed only when it is a different instance: HotSpot may reuse one OOM.
     * This is teardown, not best effort. The finally also covers a non-local return from [block].
     * Kotlin's own [use] is exactly that contract (closeFinally suppresses through the stdlib's
     * identity-checked addSuppressed), so nothing here captures a failure itself. [cleanup] cannot
     * suspend or return non-locally: it runs as the resource's close.
     */
    public inline fun <R> withCleanup(crossinline cleanup: () -> Unit, block: () -> R): R =
        AutoCloseable { cleanup() }.use { block() }
}

/**
 * One safely rendered handled failure recorded by [HandledFailures].
 *
 * [detail] is [SafeFailureText.render]'s text, or the exception's own name from [HandledFailures.recordTypeOnly], and
 * [site] is [SafeFailureText.site]'s, so no raw credential or file bytes can enter diagnostics or the in-memory ring
 * buffer.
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
        requireHandled(operation, failure)
        return keep(operation, failure, SafeFailureText.render(failure), log)
    }

    /**
     * [record] for a failure thrown by code splice did not write, such as a mode's: whatever its type, its message can
     * quote anything that code held, so the line names the exception and where it was thrown and never its words.
     */
    public fun recordTypeOnly(
        operation: String,
        failure: Throwable,
        log: LogSink = LogSink(DaemonLog::write),
    ): HandledFailureRecord {
        requireHandled(operation, failure)
        val name = failure::class.simpleName ?: "an exception"
        return keep(operation, failure, name + SafeFailureText.anySite(failure), log)
    }

    /** What is never recorded goes on up, and an interrupt is put back, before anything of [failure] is read. */
    private fun requireHandled(operation: String, failure: Throwable) {
        if (failure is CancellationException) throw failure
        if (failure is Error) throw failure
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        require(operation.isNotBlank()) { "HandledFailures.record requires a non-blank operation" }
    }

    private fun keep(operation: String, failure: Throwable, detail: String, log: LogSink): HandledFailureRecord {
        val record = HandledFailureRecord(
            operation = operation,
            detail = detail,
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
