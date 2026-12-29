// A scripted head whose codex login renews through the scripted provider itself, for the tests of one retry engine.
package splice.app.failure

import splice.core.auth.RefreshCall
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.scripted.ScriptedHead
import splice.head.scripted.ScriptedHeads
import splice.oauth.codex.CodexRefresh
import splice.provider.codex.auth.CodexAuthProvider
import java.nio.file.Path
import kotlin.io.path.writeText

/** Where the renewing head's login exchanges its refresh token: the scripted provider answers any path. */
internal const val TOKEN_PATH = "/oauth/token"

/** A signed-in codex login whose opaque access token serves as it is until a refusal asks for a renewal. */
private const val CODEX_LOGIN =
    """{"tokens":{"access_token":"scripted-access","refresh_token":"scripted-refresh","account_id":"scripted"}}"""

/** Starts a head whose codex login renews through the scripted provider's token path. */
internal object RenewingHead {
    suspend fun start(heads: ScriptedHeads, tmp: Path): ScriptedHead {
        val login = tmp.resolve("auth.json").also { it.writeText(CODEX_LOGIN) }
        return heads.custom("renewing") { tuning, log ->
            val tokenUrl = heads.provider.baseUrl + TOKEN_PATH
            val auth = CodexAuthProvider(
                authPath = login,
                authCacheMs = 0,
                refreshCall = RefreshCall { CodexRefresh(log).refresh(tokenUrl, it) },
                log = log,
            )
            PassthroughProvider(tuning.copy(auth = auth), PassthroughQuirks(tuning.key))
        }
    }
}
