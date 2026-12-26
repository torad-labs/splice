// PORT-OF: splice/app/Daemon.kt (ProviderAssembly.kimiOauthAuth) @ ed5c868 — each pooled
// credential keeps the Kimi identity used by both its refresh call and its upstream turns.
package splice.app.provider

import kotlinx.coroutines.CoroutineScope
import splice.app.provider.assembly.OAuthAccountWiring
import splice.auth.WiredAccount
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.oauth.kimi.KimiRefresh
import splice.provider.kimi.KimiAuthProvider
import splice.provider.kimi.KimiDeviceIdentity
import splice.provider.kimi.KimiOAuthEndpoints
import splice.upstream.CredentialHeaders

/** The default login also supplies the passthrough provider's device headers outside the pool. */
internal data class KimiOAuthAccount(val account: WiredAccount, val identity: KimiDeviceIdentity)

internal class KimiOAuth(
    private val probeScope: CoroutineScope,
    log: LogSink,
    private val kimiRefresh: KimiRefresh,
) {
    private val logins = OAuthAccountWiring(AuthKind.KimiOAuth, log)

    fun kimiOauthAccounts(ctx: ProviderBuild, headers: Map<String, String>): List<KimiOAuthAccount> {
        val tokenUrl = KimiOAuthEndpoints.tokenUrl(System::getenv)
        val identity = KimiDeviceIdentity()
        val identityHeaders = identity.headers()
        return logins.discover(ctx).map { login ->
            val account = login.wire(CredentialHeaders { headers + identityHeaders }) {
                KimiAuthProvider(
                    authPath = login.path,
                    authCacheMs = ctx.cfg.authCacheMs,
                    refreshCall = { refreshToken -> kimiRefresh.refresh(tokenUrl, refreshToken, identityHeaders) },
                    prefetchScope = probeScope,
                    log = login.headLog,
                )
            }
            KimiOAuthAccount(account, identity)
        }
    }
}
