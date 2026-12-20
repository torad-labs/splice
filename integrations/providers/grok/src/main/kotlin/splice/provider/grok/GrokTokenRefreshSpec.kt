// NEW: Grok's vendor half of the shared OAuth token refresh.
package splice.provider.grok

import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.upstream.credentials.TokenRefreshSpec

internal class GrokTokenRefreshSpec : TokenRefreshSpec<GrokRefreshedTokens> {
    override val tag: String = "grok"
    override val missingReason: String = "refresh response missing access_token"

    override fun clientId(env: EnvReader): String = GrokOAuthEndpoints.clientId(env)

    override fun tokenUrl(env: EnvReader): String = GrokOAuthEndpoints.tokenUrl(env)

    override fun parse(body: String): GrokRefreshedTokens? {
        val obj = JSON.parseToJsonElement(body).jsonObject
        val access = JsonScalars.str(obj, "access_token") ?: return null
        return GrokRefreshedTokens(
            accessToken = access,
            refreshToken = JsonScalars.str(obj, "refresh_token"),
            expiresIn = JsonScalars.long(obj, "expires_in"),
        )
    }
}

private val JSON = SpliceJson.ignoreUnknown
