package splice.upstream.memory

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import splice.core.memory.HeapCategory
import splice.core.memory.HeapJson
import splice.core.memory.HeapOwnerState
import splice.core.wire.MessageFragmentInputs

private data class MessageFragmentEntry(
    val input: MessageFragmentInput,
    val output: JsonElement,
    val admission: FragmentAdmission,
)

/** One fragment's charge and the [weight] the store counts for it. */
private data class FragmentAdmission(val charge: MessageFragmentCharge, val weight: Long)

/** The bounds include evicted fragments still owned by readers, across every builder/head/dialect. */
internal object MessageFragmentStore {
    private val lock = Any()
    private val heap = JvmHeap.budget.readShare()
    private val entries = LinkedHashMap<FragmentKey, MessageFragmentEntry>(
        FRAGMENT_MAX_ENTRIES,
        FRAGMENT_ACCESS_LOAD_FACTOR,
        true,
    )
    private var retainedBytes = 0L
    private var retainedEntries = 0

    /** What stays retained once every evicted fragment's readers and roots let go. An evicted fragment is charged until
     *  then, so evictions are measured against this, or one full admission would empty the cache and still not fit. */
    private var keptBytes = 0L
    private var keptEntries = 0

    fun find(key: FragmentKey, input: MessageFragmentInput): JsonElement? {
        val candidate = synchronized(lock) { entries[key]?.let { it to it.admission.charge.reader() } } ?: return null
        val prior = candidate.first
        val reader: FragmentReader = candidate.second
        // Even an empty fragment keeps its private input admitted throughout out-of-lock equality.
        return reader.use { prior.output.takeIf { input.same(prior.input) } }
    }

    fun save(key: FragmentKey, input: MessageFragmentInput, output: JsonElement): JsonElement {
        val bytes = HeapJson.add(HeapJson.text(key.context.digest), HeapJson.add(input.bytes, HeapJson.bytes(output)))
        val weight = HeapJson.add(FRAGMENT_OWNER_BYTES, bytes)
        if (weight > FRAGMENT_MAX_ENTRY_BYTES) return output
        val admission = synchronized(lock) { admitted(key, weight) } ?: return output
        var published = false
        try {
            val owned = MessageFragmentInputs.freeze(output)
            val source = input.freeze()
            // Array callers append its elements, not its wrapper. Pin the roots they actually retain.
            if (owned is JsonArray) owned.forEach(admission.charge::pin) else admission.charge.pin(owned)
            synchronized(lock) {
                entries.put(key, MessageFragmentEntry(source, owned, admission))?.let { evict(it.admission) }
            }
            published = true
            return owned
        } finally {
            if (!published) evict(admission)
        }
    }

    private fun admitted(key: FragmentKey, weight: Long): FragmentAdmission? {
        entries.remove(key)?.let { evict(it.admission) }
        evictUntilFits(weight)
        if (!fits(weight)) return null
        val lease = heap.reserve(weight, HeapCategory.RECENT_HISTORY, HeapOwnerState.ACTIVE) ?: return null
        retainedBytes += weight
        retainedEntries++
        keptBytes += weight
        keptEntries++
        val charge = MessageFragmentCharge(lease) {
            synchronized(lock) {
                retainedBytes -= weight
                retainedEntries--
            }
        }
        return FragmentAdmission(charge, weight)
    }

    private fun evict(admission: FragmentAdmission) = synchronized(lock) {
        keptBytes -= admission.weight
        keptEntries--
        admission.charge.evict()
    }

    private fun fits(weight: Long): Boolean =
        retainedBytes + weight <= FRAGMENT_MAX_BYTES && retainedEntries < FRAGMENT_MAX_ENTRIES

    private fun willFit(weight: Long): Boolean =
        keptBytes + weight <= FRAGMENT_MAX_BYTES && keptEntries < FRAGMENT_MAX_ENTRIES

    private fun evictUntilFits(weight: Long) {
        while (entries.isNotEmpty() && !willFit(weight)) {
            val eldest = entries.entries.iterator()
            val removed = eldest.next().value
            eldest.remove()
            evict(removed.admission)
        }
        // Reader-owned capacity may remain after eviction. Fall back without waiting or losing functionality.
    }
}

// why: Caps process-wide retained fragment graphs, including evicted outputs still owned by callers.
private const val FRAGMENT_MAX_BYTES = 8 * 1024 * 1024L

// why: Separately bounds metadata for tiny or empty fragments that would not exhaust the byte cap.
private const val FRAGMENT_MAX_ENTRIES = 2048

// why: Limits one admission to a sixteenth of the byte cap; larger messages still build uncached.
private const val FRAGMENT_MAX_ENTRY_BYTES = 512 * 1024L

// why: Conservatively charges entry, key and ownership bookkeeping alongside the retained JSON graphs.
private const val FRAGMENT_OWNER_BYTES = 256L

// why: Uses LinkedHashMap's standard density to balance bucket storage and lookup collisions.
private const val FRAGMENT_ACCESS_LOAD_FACTOR = 0.75f
