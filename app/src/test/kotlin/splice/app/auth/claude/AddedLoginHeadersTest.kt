// NEW: 2026-12-15 — which added Claude account a forwarding head's model list is asked with, and that the token it is
// asked with is the credential the roster recheck watches.
package splice.app.auth.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.auth.EndpointModels
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_800_000_000_000L
private const val HEAD = "claude"

class AddedLoginHeadersTest {
    private fun add(stateDir: Path, label: String, token: String, expiresAt: Long, addedAt: Long) {
        val directory = stateDir.resolve("claude-accounts").resolve(HEAD).resolve(label)
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"r-$label","expiresAt":$expiresAt}}""",
        )
        Files.writeString(directory.resolve(".splice-account.json"), """{"added_at":$addedAt}""")
    }

    private fun asked(stateDir: Path): String? =
        AddedLoginHeaders(stateDir, now = WallClock { NOW }).of(HEAD)?.get("Authorization")

    @Test
    fun `an older account whose token expired is passed over for the first live one`(@TempDir tmp: Path) {
        add(tmp, "oldest", "dead-token", expiresAt = NOW - 1, addedAt = 1)
        add(tmp, "newer", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        add(tmp, "newest", "other-live-token", expiresAt = NOW + 120_000, addedAt = 3)
        assertEquals("Bearer live-token", asked(tmp))
    }

    @Test
    fun `with no live token, the account that expires last is asked with`(@TempDir tmp: Path) {
        add(tmp, "oldest", "older-dead-token", expiresAt = NOW - 60_000, addedAt = 1)
        add(tmp, "newer", "latest-dead-token", expiresAt = NOW - 1, addedAt = 2)
        assertEquals("Bearer latest-dead-token", asked(tmp))
    }

    @Test
    fun `the token a forwarding head is asked with is the credential its roster watches`(@TempDir tmp: Path) {
        val provider = ProviderConfig(Dialect.ANTHROPIC_PASSTHROUGH, "https://api.anthropic.com", AuthConfig("client"))
        val models = EndpointModels(added = AddedLoginHeaders(tmp, now = WallClock { NOW }))
        assertNull(models.presenting(HEAD, provider), "no account added, nothing presented")
        add(tmp, "first", "first-token", expiresAt = NOW + 60_000, addedAt = 1)
        val first = models.presenting(HEAD, provider)
        assertNotNull(first, "an added account is a credential the recheck sees arrive")
        add(tmp, "first", "renewed-token", expiresAt = NOW + 120_000, addedAt = 1)
        assertNotEquals(first, models.presenting(HEAD, provider), "the pool renewing it is a change too")
    }
}
