package splice.usage.observability

import splice.core.config.EffectiveConfigObservation
import splice.core.config.EffectiveConfigObserver
import splice.core.util.Cancellables
import splice.storage.config.ConfigService
import splice.storage.io.PerfWorkBudget
import java.util.concurrent.ArrayBlockingQueue

/** Configuration publication only copies bounded scalar maps; hashing and persistence run on the owned worker. */
internal class PerfConfigTracking(
    private val config: ConfigService,
    heads: Set<String>,
    private val boot: String,
    public val history: PerfConfigHistory,
) : AutoCloseable {
    private val heads = heads.take(MAX_TRACKED_HEADS).toSet()
    private val originalsLease = PerfWorkBudget.acquire(
        this.heads.size.toLong() * CONFIG_CHANGE_HEAD_BYTES,
        PerfWorkBudget.Kind.CONFIGURATION,
    )
    private val originals = if (originalsLease == null) {
        emptyMap()
    } else {
        this.heads.associateWith {
            PerfConfigRevision.project(config.getConfig(it).asMap())
        }
    }
    private val queue = ArrayBlockingQueue<Change>(MAX_CHANGES)

    /** Where the first change that could not be queued left the settings unknown; null while every change is queued. */
    private var lostFromMs: Long? = null
    private var closed = false
    public var afterChange: PerfConfigSignal = PerfConfigSignal {}

    public fun start() {
        config.effectiveObserver = EffectiveConfigObserver(::changed)
        drain()
    }

    @Synchronized
    private fun changed(observation: EffectiveConfigObservation) {
        // A publisher may have captured this listener before close detached it.
        if (closed) return
        val bytes = heads.size.toLong() * CONFIG_CHANGE_HEAD_BYTES
        val lease = PerfWorkBudget.acquire(bytes, PerfWorkBudget.Kind.CONFIGURATION)
        // After a loss nothing more is queued until the worker drains, so the queue is what came before it.
        if (listOf(
                lostFromMs != null,
                lease == null,
                originalsLease == null,
                queue.remainingCapacity() == 0,
                !observation.headsComplete,
            ).any {
                it
            }
        ) {
            lease?.close()
            lostFromMs = lostFromMs ?: observation.unknownFromMs ?: observation.atMs
        } else {
            val values = heads.associateWith { head ->
                PerfConfigRevision.project(
                    PerfConfigRevision.effective(
                        originals.getValue(head),
                        observation.heads[head] ?: observation.global,
                    ),
                )
            }
            queue.add(Change(observation.atMs, values, requireNotNull(lease), observation.unknownFromMs))
        }
        afterChange.changed()
    }

    @Synchronized
    public fun drain() {
        while (true) {
            val change = queue.poll() ?: break
            change.lease.use { apply(change) }
        }
        lostFromMs?.let { lost -> heads.forEach { history.changed(it, lost, null, boot) } }
        lostFromMs = null
    }

    private fun apply(change: Change) {
        change.values.forEach { (head, values) ->
            change.unknownFromMs?.let { history.changed(head, it, null, boot) }
            history.changed(head, change.at, PerfConfigRevision.of(values), boot)
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        config.effectiveObserver = null
        Cancellables.withCleanup({ history.close() }) {
            Cancellables.withCleanup({ originalsLease?.close() }) { drain() }
        }
    }

    private data class Change(
        val at: Long,
        val values: Map<String, Map<String, Any?>>,
        val lease: PerfWorkBudget.Lease,
        val unknownFromMs: Long?,
    )
}

internal fun interface PerfConfigSignal {
    public fun changed()
}

// Queue eight configuration publications; overflow is reported rather than blocking the publication lane.
private const val MAX_CHANGES = 8

// Charge 32 KiB per copied head policy while the tracking worker owns its scalar configuration map.
private const val CONFIG_CHANGE_HEAD_BYTES = 32L * 1_024

// Track at most thirty-two heads so configuration snapshots have a bounded process-wide footprint.
private const val MAX_TRACKED_HEADS = 32
