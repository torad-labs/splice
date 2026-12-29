// NEW: a head that forwards caller credentials cannot share their refusal or reset.
package splice.upstream.retry

import splice.core.auth.CredentialKey
import splice.core.usage.PlanLimit
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** The effective forwarded credential is the only principal this head can prove. Keys are never logged.
 *
 *  A caller's token changes with every renewal, so a credential is remembered only while something its provider said
 *  still stands, or while a send that carries it is under way ([TrackedCooldown]). */
internal class CredentialCooldowns(
    private val clock: ElapsedClock,
    private val store: ProviderHoldStore?,
    /** The wall clock a provider's reset is read against: the client's own (RetryPacing.wall). */
    private val wall: WallClock = WallClock(System::currentTimeMillis),
) {
    private val cooldowns = ConcurrentHashMap<String, TrackedCooldown>()

    init {
        store?.credentialKeys()?.forEach { key ->
            cooldowns[key] = TrackedCooldown(RateLimitCooldown(clock, wall, store.forCredential(key)))
        }
    }

    /** No carriers means no known principal; never manufacture a login from the head or session. */
    public fun forHeaders(headers: Map<String, String>, declaredCarrier: String? = null): RateLimitCooldown? {
        val key = CredentialKey.fromHeaders(headers, declaredCarrier) ?: return null
        return forKey(key)
    }

    internal fun observed(key: String): RateLimitCooldown? = cooldowns[key]?.get()

    internal fun forKey(key: String): RateLimitCooldown = observed(key) ?: track(key)

    /** Only a new credential grows the map, so only one lets go of those with nothing left to remember. */
    private fun track(key: String): RateLimitCooldown {
        cooldowns.values.forEach(TrackedCooldown::settle)
        cooldowns.values.removeIf { it.get() == null }
        var live: RateLimitCooldown? = null
        cooldowns.compute(key) { _, tracked ->
            val known = tracked?.get()
            val cooldown = known ?: RateLimitCooldown(clock, wall, store?.forCredential(key))
            live = cooldown
            if (known == null) TrackedCooldown(cooldown) else tracked
        }
        return checkNotNull(live)
    }

    private fun remembered(): List<RateLimitCooldown> = cooldowns.values.mapNotNull { it.get() }

    public fun clear() {
        remembered().forEach(RateLimitCooldown::clear)
    }

    /** Reports aggregate pressure, never an admission verdict for an unidentified caller. */
    public val remainingMs: Long get() = remembered().maxOfOrNull(RateLimitCooldown::remainingMs) ?: 0L

    public val providerResetForMs: Long
        get() = remembered().maxOfOrNull(RateLimitCooldown::providerUnavailableForMs) ?: 0L

    /** What the provider's reset holds for the one credential [key] names, and for no other: a login whose token was
     *  renewed since leaves its old key's hold in this map and on disk, where no send can ever answer it again. */
    public fun providerResetForMs(key: String): Long = observed(key)?.providerUnavailableForMs() ?: 0L

    public val planHold: PlanLimit?
        get() = remembered().mapNotNull { it.planHold.live() }.maxByOrNull(PlanLimit::resetEpochSeconds)

    public val planHoldForMs: Long
        get() = remembered().maxOfOrNull { it.planHold.forMs() } ?: 0L
}

/** One credential's cooldown, kept here while anything its provider said still stands ([pinned]) and otherwise only by
 *  the sends that carry it. A send under way reaches the same cooldown as every other of its credential, so what it
 *  learns is never recorded on a copy the next send cannot see. */
private class TrackedCooldown(cooldown: RateLimitCooldown) : WeakReference<RateLimitCooldown>(cooldown) {
    @Volatile private var pinned: RateLimitCooldown? = null

    init {
        cooldown.onRefused = Runnable { pinned = cooldown }
        settle()
    }

    /** Unpins before it reads, never after: a refusal that lands in between has either pinned the cooldown again or is
     *  already standing when it is read. */
    fun settle() {
        val cooldown = get() ?: return
        pinned = null
        if (cooldown.standing) pinned = cooldown
    }
}
