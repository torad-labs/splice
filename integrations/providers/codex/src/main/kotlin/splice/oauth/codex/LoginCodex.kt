// NEW: ChatGPT / Codex browser-login spec. Split from LoginCommand.kt so
// that file is not billed for three vendor OAuth surfaces at once
// (concentration HIGH, 2026-08-19).
package splice.oauth.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.auth.PkceGenerator
import splice.core.json.SpliceJson
import splice.core.topology.AuthKind
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.oauth.AuthJsonResult
import splice.oauth.LoginSpec
import splice.oauth.LoopbackCallback
import splice.oauth.OAUTH_STATE_BYTES
import splice.oauth.OAuthAccountFiles
import splice.oauth.OAuthAccountIdentity
import splice.oauth.OAuthAccountLabel
import splice.oauth.OAuthAccountLabels
import splice.oauth.TokenExchange
import splice.provider.codex.auth.CodexOAuth
import splice.provider.codex.auth.CodexOAuthEndpoints
import java.nio.file.Path
import java.time.Instant

private const val ACCESS_TOKEN_KEY = "access_token"
private const val ID_TOKEN_KEY = "id_token"

public class LoginCodex {

    private val oauth = CodexOAuth()
    private val json = SpliceJson.ignoreUnknown
    private val env: EnvReader = EnvReader(System::getenv)

    public fun spec(head: String, authPath: Path, label: String? = null): LoginSpec {
        val pkce = oauth.makePkce()
        val state = PkceGenerator.randomToken(OAUTH_STATE_BYTES)
        val clientId = CodexOAuthEndpoints.clientId(env)
        val account = OAuthAccountFiles().loginAccount(
            AuthKind.ChatgptOAuth,
            authPath,
            label,
            OAuthAccountLabel(::defaultLabel),
            OAuthAccountIdentity(::signedInPerson),
        )
        return LoginSpec(
            head = head,
            authorizeUrl = oauth.buildAuthorizeUrl(pkce.challenge, state, clientId, env),
            callback = LoopbackCallback(
                port = CodexOAuthEndpoints.REDIRECT_PORT,
                path = "/auth/callback",
                expectedState = state,
            ),
            exchange = TokenExchange(
                // The OAuth token endpoint is the ISSUER's (auth.openai.com), not the API base_url —
                // env-overridable via CODEX_OAUTH_TOKEN_URL, matching the daemon's refresh path.
                url = CodexOAuthEndpoints.tokenUrl(env),
                form = { code ->
                    oauth.codexCodeExchangeForm(code, pkce.verifier, clientId, CodexOAuthEndpoints.REDIRECT_URI)
                },
                toAuthJson = ::authJson,
            ),
            authPath = authPath,
            account = account,
        )
    }

    private fun authJson(body: String): AuthJsonResult {
        val obj = json.parseToJsonElement(body).jsonObject
        val access = JsonScalars.str(obj, ACCESS_TOKEN_KEY)
            ?: return AuthJsonResult.Refused("token endpoint returned no access token; NOT signed in, nothing written")
        return AuthJsonResult.Credential(
            oauth.authJsonFromTokens(
                idToken = JsonScalars.str(obj, ID_TOKEN_KEY),
                accessToken = access,
                refreshToken = JsonScalars.str(obj, "refresh_token"),
                apiKey = null,
                nowIso = Instant.now().toString(),
            ),
        )
    }

    private fun defaultLabel(authJson: JsonObject?): String? {
        val tokens = authJson?.get("tokens") as? JsonObject ?: return null
        val accessToken = JsonScalars.str(tokens, ACCESS_TOKEN_KEY)
        val idToken = JsonScalars.str(tokens, ID_TOKEN_KEY)
        val plan = oauth.planTypeFromToken(accessToken) ?: oauth.planTypeFromToken(idToken)
        return accountId(authJson)?.let { OAuthAccountLabels.chatGpt(plan, it) }
    }

    private fun accountId(authJson: JsonObject): String? {
        val tokens = authJson["tokens"] as? JsonObject ?: return null
        return JsonScalars.str(tokens, "account_id")
            ?: oauth.accountIdFromToken(JsonScalars.str(tokens, ACCESS_TOKEN_KEY))
            ?: oauth.accountIdFromToken(JsonScalars.str(tokens, ID_TOKEN_KEY))
    }

    /** Who signed in: the person within the workspace. The account id names the workspace, which every member of a Team
     *  or Business plan shares, so alone it would take a colleague's login for this one. */
    private fun signedInPerson(authJson: JsonObject): String? {
        val account = accountId(authJson) ?: return null
        val tokens = authJson["tokens"] as? JsonObject
        val user = oauth.userIdFromToken(JsonScalars.str(tokens, ACCESS_TOKEN_KEY))
            ?: oauth.userIdFromToken(JsonScalars.str(tokens, ID_TOKEN_KEY))
        return if (user == null) account else "$account/$user"
    }
}
