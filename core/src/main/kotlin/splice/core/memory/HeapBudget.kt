// NEW: one byte ledger for every heap owner in the daemon.
package splice.core.memory

import kotlinx.coroutines.flow.StateFlow

/** Resident allowance kept outside the ledger for framework, runtime and small control objects. */
public const val HEAP_RESIDENT_BYTES: Long = 384 * 1024 * 1024L

// why: charges are estimates, not live bytes; G1 evacuation and uncharged copies need half the heap.
private const val HEAP_LEDGER_DIVISOR = 2L

// why: a request is charged about what it holds (a 1 MiB body is charged 6.5 MiB and held about 7 MiB of regions),
// so request bodies fill the ledger only as far as a quarter of the heap stays free beside the resident allowance:
// room for the runtime's own objects, the collector and the whole regions G1 gives a large array. At 768 MiB and
// under the allowance and the ledger add up to the whole heap, and a head holding its allowance in full at 256 MiB
// ran out of heap on bursts of 400 KB to 2 MB requests it had admitted, in 20 to 90% of runs (Dec 15, 2026).
private const val HEAP_FREE_DIVISOR = 4L

/** Waitable process root. Only bounded read views can close admission; leases keep their actual owner. */
public class HeapBudget(
    heapLimitBytes: Long,
    budgetBytes: Long = 0L,
) : HeapReservations() {
    override val limitBytes: Long = minOf(
        (heapLimitBytes - minOf(HEAP_RESIDENT_BYTES, heapLimitBytes / 2)).coerceAtLeast(1L),
        (heapLimitBytes / HEAP_LEDGER_DIVISOR).coerceAtLeast(1L),
    ).let { if (budgetBytes > 0L) minOf(it, budgetBytes) else it }
    private val ledger = HeapLedger(limitBytes)

    /** What the listeners admit requests against together: the part of this ledger that leaves a quarter of the heap
     *  free beside the resident allowance. At 1.5 GiB and over the ledger's half already leaves that quarter, so
     *  there this is the whole ledger. A lease taken here is debited from the ledger too, is held as long as its
     *  request is, and is not waited for. */
    public val requests: HeapReservations = HeapReadView(
        HeapLedger(
            minOf(
                limitBytes,
                heapLimitBytes - minOf(HEAP_RESIDENT_BYTES, heapLimitBytes / 2) - heapLimitBytes / HEAP_FREE_DIVISOR,
            ).coerceAtLeast(1L),
            ledger,
        ),
    )

    /** Process availability is sufficient to retry a root reservation, never a saturated child reservation. */
    public val available: StateFlow<Long> = ledger.available

    override fun readShare(): HeapReadView = HeapReadView(ledger.readShare())

    override fun reserve(bytes: Long): HeapLease? = ledger.reserve(bytes)

    override fun reserve(bytes: Long, category: HeapCategory, state: HeapOwnerState): HeapLease? =
        ledger.reserve(bytes, category, state)

    override fun observe(estimatedRetainedBytes: Long, category: HeapCategory, state: HeapOwnerState): HeapObservation =
        ledger.observe(estimatedRetainedBytes, category, state)

    /** One process-root snapshot. It contains no owner, payload or content-derived identity. */
    public fun retentionSnapshot(): HeapRetentionSnapshot = ledger.retentionSnapshot()

    /** Separate overlapping owner estimates with no admission charge, including observations from read views. */
    public fun observationSnapshot(): HeapObservationSnapshot = ledger.observationSnapshot()
}

/** Saturating byte arithmetic prevents malformed sizes from wrapping into a cheap reservation. */
public object HeapWeights {
    // why: V4-374 measured 208 MiB of request heap for a 32 MiB wire body.
    private const val REQUEST_NUMERATOR = 13L

    /** One charged socket decoder and its bounded raw read buffer. */
    public const val CONNECTION_BYTES: Long = 64 * 1024L

    // why: headers, per-call channels and ordering metadata exist before any decoded body.
    private const val REQUEST_METADATA_BYTES = 32 * 1024L

    /** Decoding and translation use the measured 13/2 request expansion, rounded upward. */
    public fun request(bytes: Long): Long =
        if (bytes > (Long.MAX_VALUE - 1L) / REQUEST_NUMERATOR) {
            Long.MAX_VALUE
        } else {
            (bytes.coerceAtLeast(1L) * REQUEST_NUMERATOR + 1L) / 2L
        }

    /** Full pre-decoding request ownership, including empty-body metadata, with saturating arithmetic. */
    public fun ingress(bytes: Long): Long {
        val body = request(bytes)
        return if (body > Long.MAX_VALUE - REQUEST_METADATA_BYTES) Long.MAX_VALUE else body + REQUEST_METADATA_BYTES
    }

    public fun multiply(bytes: Long, factor: Long): Long {
        require(bytes >= 0L && factor > 0L)
        return if (bytes > Long.MAX_VALUE / factor) Long.MAX_VALUE else bytes * factor
    }
}
