// NEW: one active day's chunk index owns its charged capacity.
// 2026-10-05: chunks are indexed in primitive arrays, a digest prefix to an entry's offset, under a hard entry
// cap. Each entry was a map node holding a hex key and a JSON reference charged at 1 KiB, and a v2 pack holds about
// 220 thousand entries when its day fills 1 GiB: about 220 MiB of heap per head, on a 2 GiB daemon.
// 2026-12-24: it names chunks by digest alone. The bodies it also remembered, and the chunk that followed each one,
// gave way to a memory of the text each chunk was cut from (TraceKnownText).
package splice.head.trace.body

import splice.core.memory.HeapCapacityException
import splice.core.memory.HeapOwners
import splice.core.memory.HeapReservations
import splice.upstream.memory.JvmHeap
import java.util.HexFormat
import java.util.UUID

// why: the most chunks one pack indexes, so its table stops at 2^20 slots of two longs and two ints, 24 MiB per head.
// The 2026-10-05 traffic fills a 1 GiB pack at about 220 thousand entries, so only a day of tiny entries meets this.
internal const val TRACE_PACK_MAX_ENTRIES: Int = 1 shl 19

// why: the first table; it doubles whenever it would pass half full.
private const val TRACE_INDEX_FIRST_SLOTS = 1 shl 10

// why: two longs and two ints per slot: the digest prefix, the entry's offset, its size and its CRC32C.
private const val TRACE_INDEX_SLOT_BYTES = 2L * Long.SIZE_BYTES + 2 * Int.SIZE_BYTES

// why: an entry another process wrote, or this one before it started, is named before anything is taken of it.
private val TRACE_ENTRY_UNCHECKED = TraceEntryCheck(bytes = 0, crc = 0)

// why: a digest's first 16 hex digits are its first 8 bytes, which key the slot.
private const val TRACE_INDEX_KEY_DIGITS = 16

/** Readers never share this writer-local index or retain a global body cache. A slot names where an entry with that
 *  digest prefix lies; the writer re-reads the entry before reusing it, so a colliding prefix costs a fresh append,
 *  never a wrong body. */
internal class TracePackIndex(val heap: HeapReservations = JvmHeap.budget) {
    var generation: UUID? = null
    var end: Long = TRACE_PACK_START_BYTES.toLong()
    var tail: TracePart? = null

    private var keys = LongArray(0)
    private var offsets = LongArray(0)

    // The size and CRC32C this writer took of each whole entry, both 0 while it has not taken them.
    private var sizes = IntArray(0)
    private var checks = IntArray(0)

    // The index outlives every table it grows through, so it owns the table's charge.
    private val tableLease = HeapOwners.charge(this, heap, 0L)

    /** How many chunks the table names. */
    var size: Int = 0
        private set

    /** Past this, new chunks still store, but no new entry grows the resident index. */
    val full: Boolean get() = size >= TRACE_PACK_MAX_ENTRIES

    /** Where the entry for [hash] lay when it was written or scanned, or null for a digest the table never met. */
    fun offset(hash: String): Long? {
        if (size == 0) return null
        val key = key(hash)
        var slot = slot(key)
        while (keys[slot] != 0L) {
            if (keys[slot] == key) return offsets[slot]
            slot = (slot + 1) and (keys.size - 1)
        }
        return null
    }

    /** A full resident index stops growing, never the pack; a smaller table grows within its heap charge. */
    fun admit() {
        if (full) return
        if ((size + 1L) * 2 <= keys.size) return
        val slots = maxOf(TRACE_INDEX_FIRST_SLOTS, keys.size * 2)
        // The table it leaves is held until every entry is copied, so its charge is too.
        val leaving = heap.reserve(tableLease.bytes) ?: throw HeapCapacityException()
        leaving.use {
            if (!tableLease.resize(slots * TRACE_INDEX_SLOT_BYTES)) throw HeapCapacityException()
            rehash(slots)
        }
    }

    private fun rehash(slots: Int) {
        val oldKeys = keys
        val oldOffsets = offsets
        val oldSizes = sizes
        val oldChecks = checks
        keys = LongArray(slots)
        offsets = LongArray(slots)
        sizes = IntArray(slots)
        checks = IntArray(slots)
        size = 0
        for (slot in oldKeys.indices) {
            val check = TraceEntryCheck(oldSizes[slot], oldChecks[slot])
            if (oldKeys[slot] != 0L) place(oldKeys[slot], oldOffsets[slot], check, replace = true)
        }
    }

    /** Names [offset] for [hash], whose whole entry has [check]; an admitted entry replaces what a colliding or stale
     *  slot named. */
    fun put(hash: String, offset: Long, check: TraceEntryCheck) {
        place(key(hash), offset, check, replace = true)
    }

    /** Names [offset] for [hash] unless an earlier entry already holds that digest. */
    fun putIfAbsent(hash: String, offset: Long) {
        place(key(hash), offset, TRACE_ENTRY_UNCHECKED, replace = false)
    }

    /** What was taken of the entry at [offset] while the table names it for [hash], or null when nothing was. */
    fun check(hash: String, offset: Long): TraceEntryCheck? =
        slotOf(hash, offset)?.takeIf { sizes[it] != 0 }?.let { TraceEntryCheck(sizes[it], checks[it]) }

    /** Records [check] for the entry at [offset], decoded and verified, while the table names it for [hash]. */
    fun verified(hash: String, offset: Long, check: TraceEntryCheck) {
        slotOf(hash, offset)?.let { checked(it, check) }
    }

    fun clear() {
        keys.fill(0L)
        offsets.fill(0L)
        sizes.fill(0)
        checks.fill(0)
        size = 0
    }

    private fun checked(slot: Int, check: TraceEntryCheck) {
        sizes[slot] = check.bytes
        checks[slot] = check.crc
    }

    /** Names [offset] and [check] in [key]'s slot, unless it names an entry already that this must not [replace]. */
    private fun place(key: Long, offset: Long, check: TraceEntryCheck, replace: Boolean) {
        var slot = slot(key)
        while (keys[slot] != 0L && keys[slot] != key) slot = (slot + 1) and (keys.size - 1)
        if (keys[slot] == 0L) {
            keys[slot] = key
            size++
        } else if (!replace) {
            return
        }
        offsets[slot] = offset
        checked(slot, check)
    }

    /** The slot naming the entry at [offset] for [hash]. */
    private fun slotOf(hash: String, offset: Long): Int? {
        if (size == 0) return null
        val key = key(hash)
        var slot = slot(key)
        while (keys[slot] != 0L && keys[slot] != key) slot = (slot + 1) and (keys.size - 1)
        return slot.takeIf { keys[it] == key && offsets[it] == offset }
    }

    private fun slot(key: Long): Int = (key xor (key ushr Int.SIZE_BITS)).toInt() and (keys.size - 1)

    /** A zero prefix would read as an empty slot, so it shares a key with one; the writer's re-read tells them
     *  apart. */
    private fun key(hash: String): Long =
        HexFormat.fromHexDigitsToLong(hash, 0, TRACE_INDEX_KEY_DIGITS).takeIf { it != 0L } ?: 1L
}
