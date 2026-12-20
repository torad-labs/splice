// NEW: Kimi's vendor half of the shared OAuth token refresh — X-Msh-* identity headers and the
// mandatory-rotation body parse.
package splice.provider.kimi

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import splice.core.util.EnvReader
import splice.upstream.credentials.TokenRefreshSpec

internal class KimiTokenRefreshSpec(private val identityHeaders: Map<String, String>) :
    TokenRefreshSpec<KimiRefreshedTokens> {
    override val tag: String = "kimi"
    override val missingReason: String = "refresh response missing rotation fields"

    override fun clientId(env: EnvReader): String = KimiOAuthEndpoints.CLIENT_ID

    override fun tokenUrl(env: EnvReader): String = KimiOAuthEndpoints.tokenUrl(env)

    override suspend fun request(
        client: HttpClient,
        tokenUrl: String,
        refreshToken: String,
        clientId: String,
    ): HttpResponse {
        val oauth = KimiOAuth()
        return client.post(tokenUrl) {
            header("Content-Type", "application/x-www-form-urlencoded")
            header("Accept", "application/json")
            identityHeaders.forEach { (k, v) -> header(k, v) }
            setBody(oauth.kimiRefreshForm(refreshToken))
        }
    }

    override fun parse(body: String): KimiRefreshedTokens? = KimiOAuth().parseKimiTokens(body)
}
