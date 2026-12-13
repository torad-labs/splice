// NEW: Muse's splice-owned account pool uses persisted inference keys and a one-shot mint seam.
// No Moonshot device identity or expiry prefetch: the account token is used only for key exchange.
package splice.app.provider.muse

import kotlinx.coroutines.CoroutineScope
import splice.app.provider.ProviderBuild
import splice.app.provider.WiredAccount
import splice.app.provider.assembly.OAuthAccountWiring
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.provider.muse.MuseAuthProvider
import splice.provider.muse.MuseKeyMintCall
import splice.upstream.CredentialHeaders

internal class MuseOAuth(
    private val probeScope: CoroutineScope,
    log: LogSink,
    private val mintCall: MuseKeyMintCall,
) {
    private val logins = OAuthAccountWiring(AuthKind.MuseOAuth, log)

    fun museOauthAccounts(ctx: ProviderBuild, headers: CredentialHeaders): List<WiredAccount> =
        logins.discover(ctx).map { login ->
            login.wire(headers) {
                MuseAuthProvider(
                    authPath = login.path,
                    log = login.headLog,
                    mintCall = mintCall,
                    authCacheMs = ctx.cfg.authCacheMs,
                    prefetchScope = probeScope,
                )
            }
        }
}
