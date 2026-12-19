package splice.observability.aggregate

import splice.core.perf.observation.PerfObservationLimits

/** Evicts only the oldest completed minute when the live cell budget is full. */
internal class PerfCellCapacity(
    private val entries: LinkedHashMap<PerfCellKey, PerfCell>,
    private val dirtyPages: PerfDirtyPages,
    private val memory: PerfMemoryAccount?,
    private val evictedMinutes: MutableSet<Long>,
) {
    // A full recorder with no clean minute gets the same miss on every stream event. A new cell or a
    // settled page can make an earlier minute eligible again; marking a page dirty can only rule one out.
    private var blockedBefore = Long.MIN_VALUE

    fun changed() {
        blockedBefore = Long.MIN_VALUE
    }

    fun evictOldestBefore(at: Long): Long? {
        if (entries.size < PerfObservationLimits.MAX_CELLS || memory == null) return null
        if (at <= blockedBefore) return null
        val oldest = entries.keys.asSequence().map(PerfCellKey::minute).distinct()
            .filter { it < at && !dirtyPages.contains(it) }.minOrNull()
        if (oldest == null) blockedBefore = at else evict(oldest)
        return oldest
    }

    private fun evict(minute: Long) {
        val stale = entries.keys.filter { it.minute == minute }
        stale.forEach(entries::remove)
        memory?.release(stale.size * PerfObservationLimits.AGGREGATE_CELL_BYTES)
        evictedMinutes += minute
    }
}
