// NEW: one token-refresh exchange for every vendor. Each provider supplies a TokenRefreshSpec (its
// endpoints and body parser); the POST, status classification, logging and shared client live here.
package splice.oauth

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import splice.core.auth.RefreshAttempt
import splice.core.json.SpliceJson
import splice.core.util.LogSink
import splice.upstream.credentials.TokenRefreshSpec

/** The one auth/refresh HTTP client shared by the token-refresh and mint hops (never ktor CIO). */
public val sharedOAuthClient: HttpClient by lazy { AuthHttpClientFactory().create() }

/** Runs one vendor refresh POST through [spec] and classifies its answer as a [RefreshAttempt]. */
public class OAuthTokenRefresh<T>(
    private val spec: TokenRefreshSpec<T>,
    private val log: LogSink,
    json: Json = SpliceJson.ignoreUnknown,
) {
    private val reply = TokenEndpointReply(json)

    public suspend fun refresh(
        tokenUrl: String,
        refreshToken: String,
        client: HttpClient = sharedOAuthClient,
    ): RefreshAttempt<T> {
        val resp = spec.request(client, tokenUrl, refreshToken, spec.clientId(System::getenv))
        return reply.classify(resp, spec.tag, log, spec.missingReason, TokenBodyParser { body -> spec.parse(body) })
    }
}
