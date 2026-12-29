// NEW: read and retained owners reserve capacity without claiming the root's waiter notification contract.
package splice.core.memory

/** Reservations and uncharged observations. Admission waiters require [HeapBudget], never a bounded read view. */
public sealed class HeapReservations {
    internal abstract val ledger: HeapLedger

    public val limitBytes: Long get() = ledger.limitBytes

    /** Null refuses capacity without waiting. The weight is never clamped. */
    public fun reserve(bytes: Long): HeapLease? = ledger.reserve(bytes)

    /** The same admission, annotated with closed category/state values for aggregate diagnostics. */
    public fun reserve(
        bytes: Long,
        category: HeapCategory,
        state: HeapOwnerState = HeapOwnerState.ACTIVE,
    ): HeapLease? = ledger.reserve(bytes, category, state)

    /**
     * Observe retained ownership without admission, including after a read view closes.
     * Estimates can overlap each other and reservations. They are not process-memory measurements.
     */
    public fun observe(
        estimatedRetainedBytes: Long,
        category: HeapCategory,
        state: HeapOwnerState = HeapOwnerState.ACTIVE,
    ): HeapObservation = ledger.observe(estimatedRetainedBytes, category, state)

    /** A nested read inherits the same ceiling and atomically debits every ancestor. */
    public fun readShare(): HeapReadView = HeapReadView(ledger.readShare())
}
