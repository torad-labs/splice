package splice.core.head

/** The lifetime of a turn route, whether it has a listener or uses the gateway's, and what a restart reads off it
 *  before it stops: the turns it is running, which of them are compactions, and whether they outlive a hand-over. A
 *  route the gateway serves for a provider is read the same way as a head, so a restart waits for the turns it would
 *  cut on either. */
public interface TurnRouteLifetime {
    /** The key the route is addressed by: a head's, or the provider's for a route the gateway serves. */
    public val key: String

    /** Whether a turn already answering on this route finishes on the running daemon at a hand-over; false on a
     *  provider that stops whole at a restart (Muse, or a local runtime with slot_affinity). */
    public val handsOver: Boolean get() = true

    /** A restart is about to read the compactions in flight and then stop: [CompactionHold.hold] makes a NEW
     *  compaction wait at admission instead of starting one the stop's drain would cut, and the drain answers it with
     *  the stopping refusal its client retries against the next daemon. Null on a route that runs no turns. */
    public val compactionHold: CompactionHold? get() = null

    /** The route's admission gate as it reads now: the turns in flight and each live slot, compactions marked. */
    public fun gate(): GateHealth = GateHealth()

    /** Stop admitting new turns and let active turns settle before their listener is closed. */
    public suspend fun drain() {}

    /** Stop admitting turns, settle their replies, and close the route. */
    public suspend fun stop()

    /** Close admission and hand over the books; return the already-started replies this daemon will finish. */
    public suspend fun retire(): Int {
        stop()
        return 0
    }

    /** Give the retained replies up to [withinMs] to end, then close the route. */
    public suspend fun finish(withinMs: Long) {
        stop()
    }
}
