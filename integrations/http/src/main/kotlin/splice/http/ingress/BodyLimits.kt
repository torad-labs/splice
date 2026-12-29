// NEW: one policy for how large a request body may be, whether its length was declared or is counted as it arrives.
package splice.http.ingress

import splice.core.failure.Decline
import splice.core.memory.HeapCategory
import splice.core.memory.HeapLease
import splice.core.memory.HeapReservations
import splice.core.memory.HeapWeights

/** What one request's body is judged against, read once at its headers: a knob changed while the body arrives applies
 *  to the next request. */
internal class BodyLimits(
    val capBytes: Long,
    private val materializedBytes: Long,
    private val heap: HeapReservations,
    private val bodies: HeapReservations,
) {
    /** Why a body of [bytes] is refused however much room there is, or null when it may be admitted. */
    fun refused(bytes: Long): Decline? {
        val body = HeapWeights.request(bytes)
        val weight = HeapWeights.ingress(bytes)
        val capacity = (heap.limitBytes - HeapWeights.CONNECTION_BYTES).coerceAtLeast(0L)
        return when {
            bytes > capBytes -> Decline.TooLarge(bytes = bytes, limit = capBytes)
            body > materializedBytes -> Decline.Unfit(body, limit = materializedBytes)
            // The request and its connection together outweigh the whole process heap.
            weight > capacity -> Decline.Unfit(weight, limit = capacity)
            else -> null
        }
    }

    /** A body that alone outweighs the share is admitted against the ledger, as every body was before the share: the
     *  share bounds a burst of bodies that fit it and turns no single body away. */
    fun reserve(bytes: Long): HeapLease? {
        val weight = HeapWeights.ingress(bytes)
        return (if (weight > bodies.limitBytes) heap else bodies).reserve(weight, HeapCategory.INGRESS)
    }

    /** Raises [lease] to a body of [bytes], by the same rule as [reserve]; false when there is no room. */
    fun grow(lease: HeapLease, bytes: Long): Boolean {
        val weight = HeapWeights.ingress(bytes)
        return when {
            weight <= lease.bytes -> true
            weight > bodies.limitBytes -> lease.resizeInRoot(weight)
            else -> lease.resize(weight)
        }
    }
}
