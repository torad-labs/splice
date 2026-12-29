package splice.observability.aggregate

/** Tracks dirty minute generations and chooses pages in round-robin order. */
internal class PerfDirtyPages {
    private val generations = LinkedHashMap<Long, Long>()
    private var generation = 0L
    private var afterMinute: Long? = null

    fun mark(minute: Long) {
        generation = if (generation == Long.MAX_VALUE) 1L else generation + 1L
        generations[minute] = generation
    }

    fun count(): Int = generations.size

    fun contains(minute: Long): Boolean = minute in generations

    /** The next dirty minute after the last one given, from the earliest again past the end. A minute that is marked
     *  while its page is written stays dirty, so the order must not depend on when each was marked. */
    fun nextMinute(): Long? {
        val after = afterMinute
        val next = generations.keys.filter { after == null || it > after }.minOrNull() ?: generations.keys.minOrNull()
        if (next != null) afterMinute = next
        return next
    }

    fun generation(minute: Long): Long? = generations[minute]

    fun expireBefore(cutoff: Long): List<Long> {
        val expired = generations.keys.filter { it < cutoff }
        expired.forEach(generations::remove)
        return expired
    }

    /** Clears [minute] unless it was marked again since [expected]. */
    fun settle(minute: Long, expected: Long): Boolean = generations.remove(minute, expected)

    fun clear() {
        generations.clear()
        afterMinute = null
    }
}
