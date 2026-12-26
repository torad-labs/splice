// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 3.4): what a helper lets in. One token bucket per claimed sender
// address and one for the helper overall. A message past either is refused with a receipt and never journaled. The
// receipts for this peer's own sends have wider buckets of their own, so that none is lost. The buckets are integers:
// a token is 1,000 units, and a bucket fills in proportion to the milliseconds since it was last asked.
package splice.sessions.peer.journal

import splice.core.util.ElapsedClock

/** How many frames one address, and all of them together, may send: a burst, then so many a minute. */
internal enum class InboundRate(val burst: Int, val perMinute: Int, val totalBurst: Int, val totalPerMinute: Int) {
    /** Spec 3.4: 60 a minute and a burst of 20 for one sender, 300 a minute for the helper. The spec fixes no burst for
     *  the whole helper; 100 is five senders' bursts. */
    MESSAGES(burst = 20, perMinute = 60, totalBurst = 100, totalPerMinute = 300),

    /** Spec 3.4: a send may bring two receipts, `held` and then its end, and a session that ends answers everything it
     *  held at once. So twice the largest limit a peer's own sends may have, 100 at once and 600 a minute. */
    RECEIPTS(burst = 200, perMinute = 1200, totalBurst = 1000, totalPerMinute = 6000),
}

// why: a same-user process can claim any address, so the table of buckets is bounded; past it the oldest bucket goes.
private const val PEER_INBOUND_MAX_ADDRESSES = 1024

// why: a token is counted in thousandths so a slow rate still fills in whole units per millisecond.
private const val PEER_INBOUND_TOKEN_UNITS = 1000L

// why: the rates are per minute and the clock counts milliseconds.
private const val PEER_INBOUND_MINUTE_MS = 60_000L

internal class InboundLimits(
    private val elapsed: ElapsedClock,
    private val rate: InboundRate = InboundRate.MESSAGES,
) {
    private val lock = Any()
    private val perAddress = LinkedHashMap<String, Bucket>()
    private val overall = Bucket(rate.totalBurst, rate.totalPerMinute, elapsed())

    private class Bucket(burst: Int, private val perMinute: Int, startMs: Long) {
        private val capacity: Long = burst * PEER_INBOUND_TOKEN_UNITS
        private var units: Long = capacity
        private var stamped: Long = startMs

        fun take(nowMs: Long): Boolean {
            val since = (nowMs - stamped).coerceAtLeast(0L)
            units = minOf(capacity, units + since * perMinute * PEER_INBOUND_TOKEN_UNITS / PEER_INBOUND_MINUTE_MS)
            stamped = nowMs
            val allowed = units >= PEER_INBOUND_TOKEN_UNITS
            if (allowed) units -= PEER_INBOUND_TOKEN_UNITS
            return allowed
        }
    }

    /** True when a frame claiming [address] (null when it claims none) may be taken now, and spends a token for it. */
    fun admit(address: String?): Boolean = synchronized(lock) {
        val now = elapsed()
        bucketFor(address.orEmpty(), now).take(now) && overall.take(now)
    }

    private fun bucketFor(key: String, now: Long): Bucket {
        val held = perAddress[key]
        if (held != null) return held
        if (perAddress.size >= PEER_INBOUND_MAX_ADDRESSES) perAddress.remove(perAddress.keys.first())
        val fresh = Bucket(rate.burst, rate.perMinute, now)
        perAddress[key] = fresh
        return fresh
    }
}
