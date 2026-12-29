// Claude Code can write a new login over the native credential file while splice describes the old one. One answer is
// about one token: never the old token's refusal under the new login's account.
package splice.auth.claude

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.claude.ClaudeAccountIdentity
import splice.accounts.claude.ClaudeLoginPlaceId
import splice.core.auth.ACCOUNT_REF_FIELD
import splice.core.auth.AccountRef
import splice.core.auth.CredentialKey
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

private const val AT_MS = 1_800_000_000_000L

class NativeLoginRotationTest {
    @TempDir
    lateinit var folder: Path

    private fun signedIn(token: String, expiresAt: Long) = Files.writeString(
        folder.resolve(CREDENTIALS_JSON),
        """{"claudeAiOauth":{"accessToken":"$token","expiresAt":$expiresAt}}""",
    )

    @Test
    fun `a login that rotates while it is described keeps its refusal under its own account`() = testApplication {
        val profiles = ClaudeCredentialProfiles(folder.resolve("state"), {})
        for (token in listOf("old-token", "newer-token")) {
            val key = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")))
            profiles.observed(key, ClaudeAccountIdentity("account-of-$token", null))
        }
        val _ = signedIn("old-token", AT_MS - 1)
        // The first look at the clock judges the old token; the new login lands right then.
        val clock = WallClock {
            val _ = signedIn("newer-token", AT_MS + 1)
            AT_MS
        }
        val auth = ClaudeNativeAuth(folder, ClaudeLoginPlaceId.NATIVE, profiles, {}, clock)
        application { routing { get("/login") { call.respondText(Json.encodeToString(auth.describe().fields)) } } }

        val said = Json.decodeFromString<Map<String, String>>(client.get("/login").bodyAsText())

        assertTrue("Access token expired" in said.getValue("refusal"), said.toString())
        assertEquals(AccountRef.of("account-of-old-token"), said[ACCOUNT_REF_FIELD])
    }
}
