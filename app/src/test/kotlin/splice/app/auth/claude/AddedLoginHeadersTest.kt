// NEW: 2026-12-15 — which added Claude account a forwarding head's model list is asked with, and what of it the
// roster recheck watches: the account and whether its token is alive, never a renewal of a live one.
package splice.app.auth.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_800_000_000_000L
private const val HEAD = "claude"

class AddedLoginHeadersTest {
    private val forwarding =
        ProviderConfig(Dialect.ANTHROPIC_PASSTHROUGH, "https://api.anthropic.com", AuthConfig("client"))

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

    private fun watching(stateDir: Path) = EndpointModels(added = AddedLoginHeaders(stateDir, now = WallClock { NOW }))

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
    fun `a provider the gateway serves under its own key is asked with a live account of its head`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "oldest", "dead-token", expiresAt = NOW - 1, addedAt = 1)
        add(tmp, "newer", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        val declared = DeclaredHeads { mapOf(HEAD to DeclaredHead("anthropic", null)) }
        val headers = AddedLoginHeaders(tmp, declared, WallClock { NOW })
        assertEquals("Bearer live-token", headers.of("anthropic")?.get("Authorization"))
        assertEquals(headers.watched(HEAD), headers.watched("anthropic"), "the same account, watched under both keys")
    }

    @Test
    fun `the recheck sees an account arrive and the one asked with die, never a renewal`(@TempDir tmp: Path) {
        val models = watching(tmp)
        assertNull(models.presenting(HEAD, forwarding), "no account added, nothing presented")
        add(tmp, "first", "first-token", expiresAt = NOW + 60_000, addedAt = 1)
        val first = checkNotNull(models.presenting(HEAD, forwarding)) { "an added account is a change it sees arrive" }
        assertFalse(first.contains("first-token"), "what the recheck keeps is never the token")
        add(tmp, "first", "renewed-token", expiresAt = NOW + 120_000, addedAt = 1)
        assertEquals(first, models.presenting(HEAD, forwarding), "a renewed live token lists the same models")
        add(tmp, "second", "second-token", expiresAt = NOW + 60_000, addedAt = 2)
        assertEquals(first, models.presenting(HEAD, forwarding), "a newer account leaves the one asked with")
        add(tmp, "first", "renewed-token", expiresAt = NOW - 1, addedAt = 1)
        assertNotEquals(first, models.presenting(HEAD, forwarding), "the one asked with dying passes to the next")
    }

    @Test
    fun `a dead account the pool renews is a change the recheck asks again for`(@TempDir tmp: Path) {
        val models = watching(tmp)
        add(tmp, "only", "dead-token", expiresAt = NOW - 1, addedAt = 1)
        val dead = models.presenting(HEAD, forwarding)
        assertNotNull(dead, "a dead account is still the one asked with")
        add(tmp, "only", "renewed-token", expiresAt = NOW + 60_000, addedAt = 1)
        assertNotEquals(dead, models.presenting(HEAD, forwarding))
    }
}
