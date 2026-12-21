// The logins a gateway turn can actually draw on. Read once per provider, never once per listed model.
package splice.app.head

import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountHolds
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountQuota
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.app.head.books.AssembledRoute
import splice.auth.HeadAccountPools
import splice.auth.PRIMARY_LABEL
import splice.auth.claude.AddedClaudeLogins
import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow
import splice.upstream.retry.RateLimitCooldown
import java.util.concurrent.TimeUnit

internal object GatewayAccounts {
    private val poolViews = HeadAccountPools()
    private val held = AddedClaudeLogins()

    suspend fun of(provider: String, route: AssembledRoute, nowSeconds: Long): GatewayRoster {
        val stores = route.books.stores.accounts
        val pool = stores.pool?.takeIf { it.active }
        if (pool != null) {
            val view = route.accounts?.view(null) ?: poolViews.controlView(pool.view(null))
            val accounts = view.accounts.filter { held.held(it.label) }
            val descriptions = pool.members.filter { held.held(it.label) }.associate { it.label to it.auth.describe() }
            return GatewayRoster(provider, view.copy(accounts = accounts), descriptions, singleLogin = false)
        }
        val auth = route.wired.auth
        val cooldown = stores.upstreamCooldowns?.observed(auth.observedCredentialKey())
        val own = stores.upstreamCooldowns?.ownLogin
        val refused = own?.refused(auth.observedCredentialKey()) == true
        val credential = HeadAccountCredential(
            ownerBlock = own?.block(auth.observedAccountRef()),
            exclusionReason = CREDENTIAL_REFUSED.takeIf { refused },
        )
        val view = single(route.books.quota.primary.snapshot(), cooldown, credential, nowSeconds)
        val descriptions = mapOf(PRIMARY_LABEL to auth.describe())
        return GatewayRoster(provider, view, descriptions, singleLogin = true)
    }

    /** A signed-in route with no pool uses its own current credential, not every key seen since daemon start, and
     *  [credential] names the block its provider put on that login until its owner acts (OwnLoginBlock). */
    private fun single(
        reading: QuotaSnapshot?,
        cooldown: RateLimitCooldown?,
        credential: HeadAccountCredential,
        nowSeconds: Long,
    ): HeadAccountPoolView {
        val short = cooldown?.remainingMs()?.takeIf { cooldown.rateLimitReply != null } ?: 0L
        val delay = maxOf(cooldown?.providerUnavailableForMs() ?: 0L, short)
        val reset = delay.takeIf { it > 0 }?.let { nowSeconds + TimeUnit.MILLISECONDS.toSeconds(it - 1) + 1 }
        val quota = HeadAccountQuota(
            window(reading?.fiveHour),
            window(reading?.sevenDay),
            observedAtEpochSeconds = reading?.observedAtEpochSeconds,
            holds = HeadAccountHolds(cooldown?.planHold?.live(), cooldown?.planHold?.models().orEmpty()),
        )
        val login = HeadAccountView(PRIMARY_LABEL, true, false, reset == null, reading?.plan, quota, credential)
        return HeadAccountPoolView(
            null,
            listOf(login),
            null,
            blockedUntilEpochSecondsByLabel = reset?.let { mapOf(PRIMARY_LABEL to it) }.orEmpty(),
        )
    }

    private fun window(value: QuotaWindow?): HeadAccountWindow =
        HeadAccountWindow(value?.usedPercent, value?.resetsAt, value?.windowSeconds)
}

/** Why a head's own login reads unauthenticated after its provider refused the credential and no renewal cured it. */
private const val CREDENTIAL_REFUSED = "its provider refused the credential; sign in again or set a new key"
