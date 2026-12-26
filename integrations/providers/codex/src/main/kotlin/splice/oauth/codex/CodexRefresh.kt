// NEW: the actual token-refresh HTTP call (POST grant_type=refresh_token) that CodexAuthProvider
// injects, now a thin use of the shared OAuthTokenRefresh helper.
// G15: TokenEndpointReply's terminal branches carry a RefreshAttempt so a confirmed invalid_grant
// (401/403/explicit invalid_grant body) is distinguishable from any other rejection at the
// CodexAuthProvider boundary.
package splice.oauth.codex

import io.ktor.client.HttpClient
import splice.core.auth.RefreshAttempt
import splice.core.util.LogSink
import splice.oauth.OAuthTokenRefresh
import splice.oauth.sharedOAuthClient
import splice.provider.codex.RefreshedTokens
import splice.provider.codex.auth.CodexTokenRefreshSpec

// The daemon log (LAYOUT-01): these lines went to bare stderr, which never reaches /mgmt/logs.
public class CodexRefresh(private val log: LogSink) {
    private val refresh = OAuthTokenRefresh(CodexTokenRefreshSpec(), log)

    /**
     * One exchange of the codex refresh token. Returns Granted tokens, InvalidGrant when auth is confirmed dead
     * (401/403/invalid_grant), Unavailable when the endpoint could not answer now (429/5xx), or Denied when a missing
     * access_token or another status makes re-prompt the honest outcome (NOT evidence the refresh token itself is
     * dead). A send that throws reaches the caller, whose provider reads it as a transport failure.
     */
    public suspend fun refresh(
        tokenUrl: String,
        refreshToken: String,
        client: HttpClient = sharedOAuthClient,
    ): RefreshAttempt<RefreshedTokens> = refresh.refresh(tokenUrl, refreshToken, client)
}
