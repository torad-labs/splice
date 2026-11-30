package splice.core.pool

import kotlinx.coroutines.flow.StateFlow
import splice.core.topology.UpstreamConfig
import java.util.concurrent.atomic.AtomicLong

private val memberGenerations = AtomicLong()

/** The lifetime of one live member. Removing and re-adding even the same config creates a different identity. */
public class UpstreamIdentity internal constructor(
    public val config: UpstreamConfig,
    /** Non-null only after a successful check and until the member goes down or is removed. */
    public val readyEpoch: StateFlow<UpstreamReadyEpoch?>,
) {
    /** Opaque identity for status clients, unique within this process and stable through reorders and checks. */
    public val generation: Long = memberGenerations.incrementAndGet()

    /** Whether the checked-healthy period a reader captured is still current. */
    public fun isReady(epoch: UpstreamReadyEpoch): Boolean = readyEpoch.value === epoch
}

/** Identity of an uninterrupted period of checked health, distinct after every recovery. */
public class UpstreamReadyEpoch internal constructor()

/** One active member's exact probe state as captured by the pool. Initial optimistic health is not readiness. */
public data class UpstreamProbeState(
    val identity: UpstreamIdentity,
    val healthy: Boolean,
    val checked: Boolean,
    val readyEpoch: UpstreamReadyEpoch?,
) {
    public val ready: Boolean get() = readyEpoch != null
}
