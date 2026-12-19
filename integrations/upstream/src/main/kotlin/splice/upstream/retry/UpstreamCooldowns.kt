// NEW: shared live single-login cooldowns so a legacy head and a gateway route over the same login share holds.
package splice.upstream.retry

import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import java.util.concurrent.TimeUnit

/** Live single-login cooldowns shared across routes that serve the same upstream credential. */
public class UpstreamCooldowns(
    private val clock: ElapsedClock,
    private val wall: WallClock = WallClock(System::currentTimeMillis),
    public val store: ProviderHoldStore? = null,
) {
    internal val cooldown: RateLimitCooldown = RateLimitCooldown(clock, wall)
    internal val credentials: CredentialCooldowns = CredentialCooldowns(clock, store, wall)

    /** The block its provider put on the one login these cooldowns serve, kept in [store]'s login-hold file. */
    public val ownLogin: OwnLoginBlock = OwnLoginBlock(store?.loginHold(), wall)

    /** Read without creating a hold or borrowing a superseded credential's refusal. */
    public fun observed(key: String?): RateLimitCooldown? = if (key == null) cooldown else credentials.observed(key)

    /** True once more than one route shares these cooldowns, so restarting one head does not wipe the other's holds. */
    @Volatile
    public var sharedAcrossRoutes: Boolean = false

    /** Migrates active persisted credential-scoped holds from [other] into [credentials] and [store], deleting each
     *  source file only after [store] confirms the migrated hold persisted. Unscoped legacy files stay untouched. */
    public fun adoptFrom(other: ProviderHoldStore) {
        val destStore = store ?: return
        val nowSeconds = TimeUnit.MILLISECONDS.toSeconds(wall())
        other.credentialKeys().forEach { key ->
            val scoped = other.forCredential(key) ?: return@forEach
            val hold = scoped.load() ?: return@forEach
            val target = destStore.forCredential(key) ?: return@forEach
            val live = credentials.forKey(key)
            live.adoptHold(hold)
            if (hold.isPersistedIn(target.load(), live.rateLimitReply, nowSeconds)) {
                scoped.save(ProviderHold(null, null))
            }
        }
    }
}
