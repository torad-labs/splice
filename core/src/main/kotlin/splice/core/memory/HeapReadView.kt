// NEW: a finite read quota refuses reservations and has no availability flow for an admission waiter.
package splice.core.memory

/** Closing ends new admission, not the charges retained by escaped lease owners. */
public class HeapReadView internal constructor(
    internal override val ledger: HeapLedger,
) : HeapReservations(), AutoCloseable {
    override fun close() {
        ledger.close()
    }
}
