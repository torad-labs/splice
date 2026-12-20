// NEW: Codex's vendor half of the shared OAuth token refresh.
package splice.provider.codex.auth

import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.provider.codex.RefreshedTokens
import splice.upstream.credentials.TokenRefreshSpec

internal class CodexTokenRefreshSpec : TokenRefreshSpec<RefreshedTokens> {
    override val tag: String = "codex"
    override val missingReason: String = "refresh response missing access_token"

    override fun clientId(env: EnvReader): String = CodexOAuthEndpoints.clientId(env)

    override fun tokenUrl(env: EnvReader): String = CodexOAuthEndpoints.tokenUrl(env)

    override fun parse(body: String): RefreshedTokens? {
        val obj = JSON.parseToJsonElement(body).jsonObject
        val access = JsonScalars.str(obj, "access_token") ?: return null
        return RefreshedTokens(
            accessToken = access,
            refreshToken = JsonScalars.str(obj, "refresh_token"),
            idToken = JsonScalars.str(obj, "id_token"),
        )
    }
}

private val JSON = SpliceJson.ignoreUnknown
