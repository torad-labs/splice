// NEW: Muse's one-shot subscription-key HTTP seam; account tokens are not inference keys.
// No retries or redirects: a hard mint failure returns to the existing auth-exclusion machinery.
package splice.oauth.muse

import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import splice.core.GATEWAY_VERSION
import splice.core.util.EnvReader
import splice.core.util.WallClock
import splice.oauth.sharedOAuthClient
import splice.provider.muse.MuseKeyMintCall
import splice.provider.muse.MuseMintAttempt
import splice.provider.muse.MuseMintMode
import splice.provider.muse.MuseOAuth
import splice.provider.muse.MuseOAuthEndpoints
import splice.upstream.retry.RetryAfter

// why: a server's Retry-After for the account token is clamped to one hour so a bad value cannot hold the login.
private const val MAX_MINT_RETRY_AFTER_MS = 3_600_000L

/** App-owned HTTP boundary, separate from provider-owned credential state and persistence. */
public class MuseRefresh(private val clock: WallClock = WallClock(System::currentTimeMillis)) : MuseKeyMintCall {
    private val oauth = MuseOAuth()

    // V4-100: the ONE Retry-After parser is splice.upstream.retry.RetryAfter. This file used to carry its own
    // copy of both RFC 7231 forms (`retryAfterMs`, deleted here) — the mirror nf_04's widened wall
    // now refuses, and the reason it mattered: only THIS copy bounded the value to the mint's hour,
    // so a second parser was a second set of ordering and clamping rules for the same header.
    private val retryAfter = RetryAfter()

    override suspend fun invoke(accessToken: String, mode: MuseMintMode): MuseMintAttempt =
        refresh(MuseOAuthEndpoints.keyUrl(EnvReader(System::getenv)), accessToken, mode)

    public suspend fun refresh(
        keyUrl: String,
        accessToken: String,
        mode: MuseMintMode,
        client: HttpClient = sharedOAuthClient,
    ): MuseMintAttempt = client.config { followRedirects = false }.use { noRedirectClient ->
        val response = noRedirectClient.post(keyUrl) {
            bearerAuth(accessToken)
            header("User-Agent", "splice/$GATEWAY_VERSION")
            accept(ContentType.Application.Json)
            val body = if (mode == MuseMintMode.ONBOARD) """{"onboard":true}""" else "{}"
            setBody(TextContent(body, ContentType.Application.Json))
        }
        val body = response.bodyAsText()
        when {
            response.status == HttpStatusCode.TooManyRequests ->
                MuseMintAttempt.RateLimited(
                    retryAfter.retryAfterMs(response.headers["Retry-After"], clock)
                        ?.coerceAtMost(MAX_MINT_RETRY_AFTER_MS),
                )
            response.status == HttpStatusCode.Unauthorized -> MuseMintAttempt.InvalidAccountToken
            response.status.isSuccess() -> oauth.parseMuseKeyResponse(body)
            // Audit, Nov 9, 2026: a mint that cannot answer now is no verdict on the account, so it holds nothing.
            response.status.value >= HttpStatusCode.InternalServerError.value ->
                MuseMintAttempt.Unavailable("key mint unavailable (HTTP ${response.status.value})")
            else -> MuseMintAttempt.Denied("key mint failed (HTTP ${response.status.value})")
        }
    }
}
