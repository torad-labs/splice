// NEW: the Kimi (Moonshot) token-refresh HTTP call — now a thin use of the shared OAuthTokenRefresh
// helper. Invariants: rotation is mandatory (a response missing refresh_token -> Denied ->
// re-prompt); 401/403 and error=="invalid_grant" are terminal; 429/500/502/503/504 Unavailable; the
// X-Msh-* device identity headers ride on the refresh POST too.
package splice.oauth.kimi

import io.ktor.client.HttpClient
import splice.core.auth.RefreshAttempt
import splice.core.util.LogSink
import splice.oauth.OAuthTokenRefresh
import splice.oauth.sharedOAuthClient
import splice.provider.kimi.KimiRefreshedTokens
import splice.provider.kimi.KimiTokenRefreshSpec

// The daemon log (LAYOUT-01): these lines went to bare stderr, which never reaches /mgmt/logs.
public class KimiRefresh(private val log: LogSink) {
    /**
     * One exchange of the kimi refresh token. Returns Granted rotated tokens, InvalidGrant when auth is confirmed dead
     * (401/403/invalid_grant), Unavailable when the endpoint could not answer now (429/5xx), or Denied when a missing
     * rotation field or another status makes re-prompt the honest outcome (NOT evidence the refresh token itself is
     * dead). A send that throws reaches the caller, whose provider reads it as a transport failure.
     */
    public suspend fun refresh(
        tokenUrl: String,
        refreshToken: String,
        identityHeaders: Map<String, String>,
        client: HttpClient = sharedOAuthClient,
    ): RefreshAttempt<KimiRefreshedTokens> =
        OAuthTokenRefresh(KimiTokenRefreshSpec(identityHeaders), log).refresh(tokenUrl, refreshToken, client)
}
