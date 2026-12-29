package splice.sessions.peercontrol

import splice.core.util.ElapsedClock
import splice.core.util.MonoClock
import splice.sessions.peer.store.PeerLimit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A peer's token bucket, in tokens, the time it was last topped up, and the time it is full again. */
private data class Bucket(val tokens: Double, val at: Long, val fullAt: Long)

/** The answer to one send against the bucket: go, or wait this many whole seconds (the `Retry-After`). */
internal sealed class SendAllowance {
    data object Go : SendAllowance()

    data class Wait(public val seconds: Long) : SendAllowance()
}

/** The send rate per peer (spec 3.4): a token bucket of the peer's burst, refilled at its sends a minute
 *  (PeerLimits: 20 and 60 by default, or the peer's own). A changed limit applies from the next send. */
public class PeerSendRate(private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs)) {
    private val buckets = ConcurrentHashMap<String, Bucket>()

    internal fun take(peer: String, limit: PeerLimit = PeerLimit()): SendAllowance {
        val burst = limit.burst.toDouble()
        val refillPerMs = limit.perMinute.toDouble() / TimeUnit.MINUTES.toMillis(1)
        var allowance: SendAllowance = SendAllowance.Go
        val asked = clock()
        // a full bucket is what a new sender starts with, so only who sent lately is remembered
        buckets.values.removeIf { it.fullAt <= asked }
        buckets.compute(peer) { _, held ->
            val now = clock()
            val tokens = if (held == null) burst else minOf(burst, held.tokens + (now - held.at) * refillPerMs)
            val left = if (tokens >= 1.0) tokens - 1.0 else tokens
            if (tokens >= 1.0) {
                allowance = SendAllowance.Go
            } else {
                val waitSeconds = (1.0 - tokens) / refillPerMs / TimeUnit.SECONDS.toMillis(1)
                allowance = SendAllowance.Wait(kotlin.math.ceil(waitSeconds).toLong().coerceAtLeast(1))
            }
            Bucket(left, now, now + kotlin.math.ceil((burst - left) / refillPerMs).toLong())
        }
        return allowance
    }

    /** Forgets [peer]'s bucket, on revoke. */
    public fun forget(peer: String) {
        buckets.remove(peer)
    }
}
