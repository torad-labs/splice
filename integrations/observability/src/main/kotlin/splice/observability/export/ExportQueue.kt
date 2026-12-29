package splice.observability.export

import io.opentelemetry.sdk.trace.data.SpanData
import splice.storage.io.PerfWorkBudget
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

internal data class ExportQueued(val event: ExportEvent?, val span: SpanData?, val lease: PerfWorkBudget.Lease)

internal class ExportQueue(private val exportsLogs: Boolean = false) : AutoCloseable {
    private val queue = ArrayBlockingQueue<ExportQueued>(QUEUE_CAPACITY)
    private var closed = false
    val dropped = AtomicLong()
    val enqueued = AtomicLong()

    /** The log signal's counts: an event queued for the log export is pending from here until its export ends. */
    val logs = ExportSignalStatus()

    @Synchronized
    fun offer(event: ExportEvent?, span: SpanData?): Boolean {
        // Only this method adds, one caller at a time, so a free place found here is still free below.
        val free = !closed && queue.remainingCapacity() > 0
        val lease = if (free) PerfWorkBudget.acquire(QUEUED_EXPORT_EVENT_BYTES) else null
        val logged = exportsLogs && event != null
        if (lease == null) {
            dropped.incrementAndGet()
            if (logged) logs.dropped.incrementAndGet()
            return false
        }
        // Counted before the worker can see it, so a drain that ends at once never takes off what was not yet added.
        enqueued.incrementAndGet()
        if (logged) {
            logs.enqueued.incrementAndGet()
            logs.pending.incrementAndGet()
        }
        queue.add(ExportQueued(event, span, lease))
        return true
    }

    fun poll(): ExportQueued? = queue.poll()
    fun pending(): Int = queue.size

    @Synchronized
    fun stop() { closed = true }

    @Synchronized
    override fun close() {
        closed = true
        var entry = queue.poll()
        while (entry != null) {
            entry.lease.close()
            dropped.incrementAndGet()
            entry = queue.poll()
        }
    }
}

// Keep at most 256 pending events so a slow collector cannot accumulate inference work indefinitely.
private const val QUEUE_CAPACITY = 256

// Charge 8 KiB for each sanitized event and its queue ownership until the export attempt finishes.
private const val QUEUED_EXPORT_EVENT_BYTES = 8_192L
