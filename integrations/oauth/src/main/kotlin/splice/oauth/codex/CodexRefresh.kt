// NEW: the actual token-refresh HTTP call (POST grant_type=refresh_token) that CodexAuthProvider
// injects. Lives in :integrations-oauth so :providers-codex stays HTTP-client-agnostic and
// unit-testable with a fake refreshCall.
// G15: TokenEndpointReply's terminal branches carry a RefreshAttempt so a confirmed invalid_grant
// (401/403/explicit invalid_grant body) is distinguishable from any other rejection at the
// CodexAuthProvider boundary.
// Failure-handling slice 4: one call is one exchange. The loop of three POSTs it ran through RefreshRetry is the turn's
// retry engine's now, which asks again 2 s and then 4 s later on an Unavailable answer (TokenEndpointReply).
package splice.oauth.codex

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import splice.core.auth.RefreshAttempt
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.oauth.AuthHttpClientFactory
import splice.oauth.TokenEndpointReply
import splice.provider.codex.RefreshedTokens
import splice.provider.codex.auth.CodexOAuthEndpoints

// FILE SCOPE ON PURPOSE (Kotlin style law relocation, 2026-08-15): the lazy client is the default
// argument of [CodexRefresh.refresh], so it must stay a per-JVM singleton. Held as a member it
// would become per-instance, and a caller that constructs CodexRefresh per refresh would open a
// new JDK HttpClient every time.
private val refreshClient by lazy { AuthHttpClientFactory().create() }
private val json = Json { ignoreUnknownKeys = true }

// The daemon log (LAYOUT-01): these lines went to bare stderr, which never reaches /mgmt/logs.
public class CodexRefresh(private val log: LogSink) {

    private val reply = TokenEndpointReply(json)

    /**
     * One exchange of the codex refresh token. Returns Granted tokens, InvalidGrant when auth is confirmed dead
     * (401/403/invalid_grant), Unavailable when the endpoint could not answer now (429/5xx), or Denied when a missing
     * access_token or another status makes re-prompt the honest outcome (NOT evidence the refresh token itself is
     * dead). A send that throws reaches the caller, whose provider reads it as a transport failure.
     */
    public suspend fun refresh(
        tokenUrl: String,
        refreshToken: String,
        client: HttpClient = refreshClient,
    ): RefreshAttempt<RefreshedTokens> {
        val resp = reply.postFormRefresh(client, tokenUrl, refreshToken, CodexOAuthEndpoints.clientId(System::getenv))
        return reply.classify(resp, "codex", log, "refresh response missing access_token", ::parseCodexRefresh)
    }

    private fun parseCodexRefresh(body: String): RefreshedTokens? {
        val obj = json.parseToJsonElement(body).jsonObject
        val access = JsonScalars.str(obj, "access_token") ?: return null
        return RefreshedTokens(
            accessToken = access,
            refreshToken = JsonScalars.str(obj, "refresh_token"),
            idToken = JsonScalars.str(obj, "id_token"),
        )
    }
}
