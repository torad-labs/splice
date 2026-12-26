// NEW: masked auth.json introspection for `splice status`. Split from
// CodexAuthProvider.kt so the refresh ladder is not billed for display
// formatting (concentration HIGH, 2026-08-19). synthesizeExpiryMs stays
// on the provider (sh_01).
package splice.provider.codex.auth

import kotlinx.serialization.json.JsonObject
import splice.core.auth.ACCOUNT_REF_FIELD
import splice.core.auth.AccountRef
import splice.core.auth.AuthDescription
import splice.core.auth.INVALID_GRANT_REASON
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.upstream.credentials.TokenRenewal
import java.nio.file.Files
import java.nio.file.Path

private const val KIND = "chatgpt-oauth"
private const val FIELD_TOKENS = "tokens"
private const val FIELD_ACCESS_TOKEN = "access_token"
private const val FIELD_ACCOUNT_ID = "account_id"
private const val FIELD_LAST_REFRESH = "last_refresh"
private const val MAX_EMAIL_CHARS = 254

internal class CodexAuthDescribe(
    private val authPath: Path,
    private val authJson: CodexAuthJson,
    private val renewal: TokenRenewal,
) {
    private val oauth = CodexOAuth()

    suspend fun describe(): AuthDescription {
        val out = mutableMapOf("auth_path" to authPath.toString())
        val presentOutcome = Cancellables.runCatchingCancellable {
            val raw = authJson.parseObject()
            val tokens = raw[FIELD_TOKENS] as? JsonObject
            val hasAccess = JsonScalars.str(tokens, FIELD_ACCESS_TOKEN)?.isNotEmpty() == true
            out.putAll(identityFields(tokens))
            JsonScalars.str(raw, FIELD_LAST_REFRESH)?.let { out[FIELD_LAST_REFRESH] = it }
            hasAccess
        }
        val readFailure = presentOutcome.exceptionOrNull()
        val present = readFailure == null && presentOutcome.getOrThrow()
        readFailure?.let { failure ->
            // DR-59: indeterminate is not logged-out — name it in the description instead.
            val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                !Files.exists(authPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent) out["read_error"] = SafeFailureText.render(failure)
        }
        if (renewal.latch.isLatched(renewal.identity())) out["refresh_latched"] = INVALID_GRANT_REASON
        return AuthDescription(present = present, kind = KIND, fields = out)
    }

    private fun identityFields(tokens: JsonObject?): Map<String, String> = buildMap {
        JsonScalars.str(tokens, FIELD_ACCOUNT_ID)?.takeIf(String::isNotBlank)
            ?.let { put(ACCOUNT_REF_FIELD, AccountRef.of(it)) }
        accountEmail(tokens)?.let { put("email", it) }
    }

    private fun accountEmail(tokens: JsonObject?): String? {
        val email = JsonScalars.str(oauth.decodeJwtClaims(JsonScalars.str(tokens, FIELD_ID_TOKEN)), "email")
            ?.trim() ?: return null
        if (email.isEmpty() || email.length > MAX_EMAIL_CHARS) return null
        return email.takeIf { '@' in it && it.none(Char::isISOControl) }
    }
}
