// NEW: xAI SuperGrok browser-login spec. Split from LoginCommand.kt so
// that file is not billed for three vendor OAuth surfaces at once
// (concentration HIGH, 2026-08-19).
package splice.oauth.grok

import splice.core.auth.PkceGenerator
import splice.core.topology.AuthKind
import splice.core.util.EnvReader
import splice.oauth.AuthJsonResult
import splice.oauth.LoginSpec
import splice.oauth.LoopbackCallback
import splice.oauth.OAUTH_STATE_BYTES
import splice.oauth.OAuthAccountFiles
import splice.oauth.TokenExchange
import splice.provider.grok.GrokOAuth
import splice.provider.grok.GrokOAuthEndpoints
import java.nio.file.Path
import java.time.Instant

public class LoginGrok {

    private val oauth = GrokOAuth()
    private val env: EnvReader = EnvReader(System::getenv)

    public fun spec(head: String, authPath: Path, label: String? = null): LoginSpec {
        val pkce = oauth.makeGrokPkce()
        val state = PkceGenerator.randomToken(OAUTH_STATE_BYTES)
        val nonce = PkceGenerator.randomToken(OAUTH_STATE_BYTES)
        val clientId = GrokOAuthEndpoints.clientId(env)
        val account = OAuthAccountFiles().loginAccount(AuthKind.GrokOAuth, authPath, label)
        return LoginSpec(
            head = head,
            authorizeUrl = oauth.buildGrokAuthorizeUrl(pkce.challenge, state, nonce, clientId, env),
            callback = LoopbackCallback(
                port = GrokOAuthEndpoints.REDIRECT_PORT,
                path = "/callback",
                expectedState = state,
            ),
            exchange = TokenExchange(
                url = GrokOAuthEndpoints.tokenUrl(env),
                form = { code ->
                    oauth.grokCodeExchangeForm(
                        code = code,
                        verifier = pkce.verifier,
                        challenge = pkce.challenge,
                        clientId = clientId,
                        redirectUri = GrokOAuthEndpoints.REDIRECT_URI,
                    )
                },
                toAuthJson = { body ->
                    AuthJsonResult.Credential(
                        oauth.grokAuthJsonFromTokenResponse(
                            body,
                            fallbackRefresh = null,
                            nowMs = System.currentTimeMillis(),
                            nowIso = Instant.now().toString(),
                        ),
                    )
                },
            ),
            authPath = authPath,
            account = account,
        )
    }
}
