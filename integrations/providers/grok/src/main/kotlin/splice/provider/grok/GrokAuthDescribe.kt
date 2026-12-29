package splice.provider.grok

import splice.core.auth.AuthDescription
import splice.core.auth.INVALID_GRANT_REASON
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LoopbackOverride
import splice.core.util.SafeFailureText
import splice.upstream.credentials.TokenRenewal
import java.nio.file.Files
import java.nio.file.Path

public object GrokOAuthEndpoints {
    public const val DEFAULT_CLIENT_ID: String = "b1a00492-073a-47ea-816f-4c329264a828"
    public const val REDIRECT_PORT: Int = 56121
    public const val REDIRECT_URI: String = "http://127.0.0.1:56121/callback"
    public const val SCOPE: String = "openid profile email offline_access grok-cli:access api:access"

    public fun issuer(env: EnvReader): String =
        LoopbackOverride.url(env, "GROK_OAUTH_ISSUER", "https://auth.x.ai").trimEnd('/')

    public fun authorizeUrl(env: EnvReader): String =
        LoopbackOverride.url(env, "GROK_OAUTH_AUTHORIZE_URL", "${issuer(env)}/oauth2/authorize")

    // discovery would resolve this, but the CLI's endpoint is stable; env-overridable for safety.
    public fun tokenUrl(env: EnvReader): String =
        LoopbackOverride.url(env, "GROK_OAUTH_TOKEN_URL", "${issuer(env)}/oauth2/token")

    public fun clientId(env: EnvReader): String =
        env("GROK_OAUTH_CLIENT_ID") ?: DEFAULT_CLIENT_ID
}

internal class GrokAuthDescribe(
    private val authPath: Path,
    private val authJson: GrokAuthJson,
    private val renewal: TokenRenewal,
) {
    internal fun describe(): AuthDescription {
        val presentOutcome = Cancellables.runCatchingCancellable {
            JsonScalars.str(authJson.tokensOf(), "access_token") != null
        }
        val readFailure = presentOutcome.exceptionOrNull()
        val present = readFailure == null && presentOutcome.getOrThrow()
        return AuthDescription(
            present = present,
            kind = "grok-oauth",
            fields = buildMap {
                put("auth_path", authPath.toString())
                put("login", "browser")
                if (renewal.latch.isLatched(renewal.identity())) put("refresh_latched", INVALID_GRANT_REASON)
                readFailure?.let { failure ->
                    // DR-59: indeterminate is not logged-out — name it in the description instead.
                    val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                        !Files.exists(authPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    if (!genuinelyAbsent) put("read_error", SafeFailureText.render(failure))
                }
            },
        )
    }
}
