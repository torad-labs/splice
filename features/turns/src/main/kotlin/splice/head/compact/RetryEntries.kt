// NEW: the one shelf behind both kinds of retry answer: a streamed compaction's recording (CompactionReplay) and a
// non-stream turn's held reply (HeldCollectAnswers). How long an entry lives and which one makes room are decided here.
package splice.head.compact

import splice.core.util.ElapsedClock

/** Whether a kept value is over: its drive ended, so nothing in this process still writes to it. */
internal fun interface EntrySettled<T> {
    operator fun invoke(value: T): Boolean
}

/** Values by retry key, each for [ttlMs] on [clock] and never more than [capacity] together. The owner's lock guards
 *  every call. */
internal class RetryEntries<T : Any>(
    private val clock: ElapsedClock,
    private val ttlMs: Long,
    private val capacity: Int,
    private val settled: EntrySettled<T>,
) {
    private data class Entry<T>(val value: T, val startedAtMs: Long)

    private val entries = LinkedHashMap<String, Entry<T>>()

    /** Keeps [value] under [key] in place of what was there, as one that is [ageMs] old already.
     *
     *  Past capacity a settled entry goes before one still in flight: a compaction is put here as it STARTS, so
     *  insertion order alone would evict the oldest-begun entry while its drive is still running and its retry has not
     *  arrived yet (review of PR 137). Only when every entry is in flight does the oldest go. */
    fun put(key: String, value: T, ageMs: Long = 0L) {
        expire()
        entries[key] = Entry(value, clock() - ageMs)
        if (entries.size > capacity) {
            entries.remove(entries.entries.firstOrNull { settled(it.value.value) }?.key ?: entries.keys.first())
        }
    }

    /** What a retry under [key] may be answered from, or null when nothing is kept or its time is over. */
    fun find(key: String): T? {
        expire()
        return current(key)
    }

    /** What [key] names now, its time over or not: what a drive that ends compares itself with. */
    fun current(key: String): T? = entries[key]?.value

    fun remove(key: String) {
        entries.remove(key)
    }

    /** Every value held, in the order they were put. */
    fun values(): List<T> = entries.values.map { it.value }

    private fun expire() {
        val now = clock()
        entries.entries.removeIf { now - it.value.startedAtMs > ttlMs }
    }
}
