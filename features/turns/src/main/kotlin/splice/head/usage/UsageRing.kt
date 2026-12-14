// PORT-OF: UsageHud.kt (UsageStore) @ d8653a0 — invariants unchanged: the 5h ring's CME-safe
// in-memory mutation, moved verbatim onto its own collaborator (HD-24, 2026-08-17). CALLERS HOLD
// ringLock for every access; the deque itself never escapes the lock (the audit's CME finding).
package splice.head.usage

// New writes aggregate by minute (~300 rows/5h); retain the legacy high cap so existing
// per-turn files load without data loss and are compacted naturally as the window advances.
private const val MAX_RING_ENTRIES = 50_000
private const val USAGE_BUCKET_MS = 60_000L

/** One immutable minute-aggregated output-token bucket held in memory under [UsageRing]'s lock. */
internal data class UsageBucket(val timestampMs: Long, val outputTokens: Long)

/** The live 5h output-token ring: CME-safe in-memory mutation under [ringLock], initialized once
 *  from [ringFile] at construction. */
internal class UsageRing(ringFile: UsageRingFile, initialCutoff: Long) {
    private val ringLock = Any()
    private val cachedRing = ArrayDeque<UsageBucket>()
    private var mutationVersion = 0L

    init {
        // Load/trim the bounded legacy ring while the head is assembled, not on the first
        // completed turn. Every append on the turn path is then memory-only plus an async enqueue.
        synchronized(ringLock) {
            cachedRing.addAll(ringFile.readEntriesFromDisk())
            trimUnderLock(initialCutoff)
        }
    }

    // In-memory updates are immediate. Returns whether an entry was appended, so the caller
    // schedules a coalesced flush only then — equivalent to the pre-split `if (outputTokens <= 0)
    // return`, which skipped scheduling by skipping this whole block.
    internal fun appendOutputTokens(now: Long, outputTokens: Long): Boolean {
        if (outputTokens <= 0) return false
        synchronized(ringLock) {
            trimUnderLock(now - FIVE_HOURS_MS)
            val previous = cachedRing.lastOrNull()
            val sameBucket = previous != null && previous.timestampMs / USAGE_BUCKET_MS == now / USAGE_BUCKET_MS
            if (sameBucket) {
                cachedRing.removeLast()
                cachedRing.addLast(UsageBucket(now, previous.outputTokens + outputTokens))
            } else {
                cachedRing.addLast(UsageBucket(now, outputTokens))
            }
            while (cachedRing.size > MAX_RING_ENTRIES) cachedRing.removeFirst()
            mutationVersion += 1
        }
        return true
    }

    /** Entry count + summed output tokens for entries newer than [cutoff] (readState). */
    internal fun stats(cutoff: Long): Pair<Int, Long> = synchronized(ringLock) {
        trimUnderLock(cutoff)
        cachedRing.size to cachedRing.sumOf(UsageBucket::outputTokens)
    }

    /** Trimmed-to-cutoff snapshot + the version it was taken at (flushNow). */
    internal fun trimmedSnapshot(cutoff: Long): Pair<List<UsageBucket>, Long> = synchronized(ringLock) {
        trimUnderLock(cutoff)
        cachedRing.toList() to mutationVersion
    }

    /** Untrimmed snapshot of the cached ring + the version it was taken at (flushScheduled). */
    internal fun snapshot(): Pair<List<UsageBucket>, Long> = synchronized(ringLock) {
        cachedRing.toList() to mutationVersion
    }

    /** Whether a mutation has landed since [version] was persisted (flushScheduled's reschedule check). */
    internal fun isDirtierThan(version: Long): Boolean = synchronized(ringLock) { mutationVersion > version }

    /** Drop entries older than [cutoff]. CALLERS HOLD [ringLock] — the deque itself never escapes the lock. */
    private fun trimUnderLock(cutoff: Long) {
        while (cachedRing.isNotEmpty() && cachedRing.first().timestampMs <= cutoff) {
            cachedRing.removeFirst()
        }
    }
}
