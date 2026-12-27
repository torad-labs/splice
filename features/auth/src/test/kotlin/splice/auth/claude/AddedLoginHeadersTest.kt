// NEW: 2026-12-15 — which added Claude accounts a forwarding head's model list is asked with, in what order, and
// what of them the roster recheck watches: the account tried first and how its token stands, never a renewal of a
// live one.
package splice.auth.claude

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.auth.EndpointModels
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.topology.TopologyExtensions
import splice.core.util.WallClock
import splice.models.roster.DeclaredHead
import splice.models.roster.DeclaredHeads
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val NOW = 1_800_000_000_000L
private const val HEAD = "claude"

class AddedLoginHeadersTest {
    private val forwarding =
        ProviderConfig(Dialect.ANTHROPIC_PASSTHROUGH, "https://api.anthropic.com", AuthConfig("client"))

    /** Files an account as a sign-in does; a null [expiresAt] leaves the expiry out of its credential file. */
    private fun add(stateDir: Path, label: String, token: String, expiresAt: Long?, addedAt: Long) {
        val directory = stateDir.resolve("claude-accounts").resolve(HEAD).resolve(label)
        Files.createDirectories(directory)
        val expiry = expiresAt?.let { ""","expiresAt":$it""" }.orEmpty()
        Files.writeString(
            directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"r-$label"$expiry}}""",
        )
        Files.writeString(directory.resolve(".splice-account.json"), """{"added_at":$addedAt}""")
    }

    private fun tried(headers: AddedLoginHeaders, head: String = HEAD): List<String?> =
        headers.of(head).map { it.headers["Authorization"] }

    private fun tried(stateDir: Path): List<String?> = tried(AddedLoginHeaders(stateDir, now = WallClock { NOW }))

    private fun watching(stateDir: Path) = EndpointModels(added = AddedLoginHeaders(stateDir, now = WallClock { NOW }))

    @Test
    fun `an older account whose token expired is passed over, and every live one is tried in the pool's order`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "oldest", "dead-token", expiresAt = NOW - 1, addedAt = 1)
        add(tmp, "newer", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        add(tmp, "newest", "other-live-token", expiresAt = NOW + 120_000, addedAt = 3)
        assertEquals(listOf("Bearer live-token", "Bearer other-live-token"), tried(tmp))
    }

    @Test
    fun `with no live token, the account that expires last is asked with`(@TempDir tmp: Path) {
        add(tmp, "oldest", "older-dead-token", expiresAt = NOW - 60_000, addedAt = 1)
        add(tmp, "newer", "latest-dead-token", expiresAt = NOW - 1, addedAt = 2)
        assertEquals(listOf("Bearer latest-dead-token"), tried(tmp))
    }

    @Test
    fun `an account whose file names no expiry is tried after every live one, as the pool holds nothing there`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "oldest", "undated-token", expiresAt = null, addedAt = 1)
        add(tmp, "newer", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        assertEquals(listOf("Bearer live-token", "Bearer undated-token"), tried(tmp))
        add(tmp, "newer", "dead-token", expiresAt = NOW - 1, addedAt = 2)
        assertEquals(listOf("Bearer undated-token"), tried(tmp), "with no live one, it is tried before a dead one")
    }

    @Test
    fun `a provider the gateway serves under its own key is asked with the live accounts of its head`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "oldest", "dead-token", expiresAt = NOW - 1, addedAt = 1)
        add(tmp, "newer", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        val declared = DeclaredHeads { mapOf(HEAD to DeclaredHead("anthropic", null)) }
        val headers = AddedLoginHeaders(tmp, declared, WallClock { NOW })
        assertEquals(listOf("Bearer live-token"), tried(headers, "anthropic"))
        assertEquals(headers.watched(HEAD), headers.watched("anthropic"), "the same account, watched under both keys")
    }

    @Test
    fun `a pre-migration Claude account survives removal of its head without a link`(@TempDir tmp: Path) = runTest {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val topology = Topology(providers = mapOf("anthropic" to forwarding))
        boot.beforeDiscovery(topology)
        boot.beforeDiscovery(topology)

        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertEquals(listOf("Bearer live-token"), tried(headers, "anthropic"))
        assertEquals(emptyList<String>(), tried(headers))
        val folders = ClaudeAccountFolders(tmp)
        assertEquals("live-token", folders.token("anthropic", "work"))
        folders.remove("anthropic", "work")
        assertNull(headers.watched("anthropic"))
    }

    @Test
    fun `the logins of a head that is off stay where they are, and move once it is gone from a clean file`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val gone = Topology(providers = mapOf("anthropic" to forwarding))
        val misspelled = SwitchedOff("heads.$HEAD", "port expects integer", names = setOf(HEAD))
        boot.beforeDiscovery(gone.copy(extensions = TopologyExtensions(off = listOf(misspelled))))
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertEquals(listOf("Bearer live-token"), tried(headers), "its folder is still its own")
        assertEquals(emptyList<String>(), tried(headers, "anthropic"))

        boot.beforeDiscovery(gone)
        assertEquals(listOf("Bearer live-token"), tried(headers, "anthropic"))
    }

    @Test
    fun `an empty second head does not hide the only managed account after both are removed`(@TempDir tmp: Path) {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val topology = Topology(providers = mapOf("work" to forwarding))
        val heads = mapOf(HEAD to HeadConfig("work", 3099, "test"), "other" to HeadConfig("work", 3100, "other"))
        boot.beforeDiscovery(topology.copy(heads = heads))
        boot.beforeDiscovery(topology)
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertEquals(listOf("Bearer live-token"), tried(headers, "work"))
    }

    @Test
    fun `a renamed provider inherits only its own former head, never a different model endpoint`(@TempDir tmp: Path) {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val topology = Topology(providers = mapOf("work" to forwarding))
        boot.beforeDiscovery(topology.copy(heads = mapOf(HEAD to HeadConfig("work", 3099, "work"))))
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertEquals(listOf("Bearer live-token"), tried(headers))
        val changed = forwarding.copy(modelsUrl = "https://example.invalid/models")
        boot.beforeDiscovery(Topology(providers = mapOf("work" to changed)))
        assertNull(headers.watched("work"))
        boot.beforeDiscovery(topology)
        assertEquals(listOf("Bearer live-token"), tried(headers, "work"))
    }

    @Test
    fun `a custom endpoint cannot claim a legacy or previously bound first party folder`(@TempDir tmp: Path) {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val changed = forwarding.copy(baseUrl = "https://example.invalid")
        boot.beforeDiscovery(Topology(providers = mapOf("anthropic" to changed)))
        val renamed = Topology(providers = mapOf("work" to forwarding))
        boot.beforeDiscovery(renamed.copy(heads = mapOf(HEAD to HeadConfig("work", 3099, "test"))))
        boot.beforeDiscovery(Topology(providers = mapOf("anthropic" to forwarding)))
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertNull(headers.watched("anthropic"))
        assertEquals(listOf("Bearer live-token"), tried(headers))
    }

    @Test
    fun `an existing provider pool and a live head never lose ownership`(@TempDir tmp: Path) {
        add(tmp, "work", "live-token", NOW + 60_000, 1)
        val boot = ClaudeAccountMigration(tmp) {}
        val topology = Topology(providers = mapOf("anthropic" to forwarding))
        boot.beforeDiscovery(topology.copy(heads = mapOf(HEAD to HeadConfig("anthropic", 3099, "test"))))
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        assertNull(headers.watched("anthropic"))
        Files.createDirectories(ClaudeAccountPaths(tmp).accounts("anthropic"))
        boot.beforeDiscovery(topology)
        assertEquals(listOf("Bearer live-token"), tried(headers))
        assertNull(headers.watched("anthropic"))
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

    private fun nativeHeaders(home: Path, state: Path): AddedLoginHeaders {
        val paths = StatePaths(state, homeDir = home)
        val locations = ClaudeLoginLocations(paths).read(Topology(providers = mapOf(HEAD to forwarding)))
        return AddedLoginHeaders(state, now = WallClock { NOW }, native = locations.single())
    }

    @Test
    fun `a native Claude Code login is asked first and only read, never copied`(@TempDir tmp: Path) {
        val state = tmp.resolve("state")
        val claude = tmp.resolve(".claude")
        Files.createDirectories(claude)
        val credentials = claude.resolve(".credentials.json")
        Files.writeString(
            credentials,
            """{"claudeAiOauth":{"accessToken":"native-token","refreshToken":"native-refresh",""" +
                """"expiresAt":${NOW + 60_000}}}""",
        )
        val headers = nativeHeaders(tmp, state)
        assertEquals(listOf("Bearer native-token"), tried(headers))
        assertFalse(Files.exists(state.resolve("claude-accounts")), "the native login is never copied into splice")

        add(state, "added", "added-token", expiresAt = NOW + 60_000, addedAt = 1)
        assertEquals(
            listOf("Bearer native-token", "Bearer added-token"),
            tried(headers),
            "the native login is tried before added accounts",
        )
        assertEquals(emptyList<String>(), tried(headers, head = "other"), "only claude reads ~/.claude")

        Files.writeString(
            credentials,
            """{"claudeAiOauth":{"accessToken":"native-token","refreshToken":"native-refresh",""" +
                """"expiresAt":${NOW - 1}}}""",
        )
        assertEquals(
            listOf("Bearer added-token"),
            tried(headers),
            "an expired native login falls back to added accounts",
        )
    }

    @Test
    fun `the recheck sees a native Claude Code login arrive and expire, and sees no token`(@TempDir tmp: Path) {
        val state = tmp.resolve("state")
        val claude = tmp.resolve(".claude")
        Files.createDirectories(claude)
        val credentials = claude.resolve(".credentials.json")
        val headers = nativeHeaders(tmp, state)
        val models = EndpointModels(added = headers)
        assertNull(models.presenting(HEAD, forwarding), "no login, nothing presented")

        Files.writeString(
            credentials,
            """{"claudeAiOauth":{"accessToken":"native-token","expiresAt":${NOW + 60_000}}}""",
        )
        val live = checkNotNull(models.presenting(HEAD, forwarding)) { "a native login is a change it sees arrive" }
        assertFalse("native-token" in live, "what the recheck keeps is never the token")
        assertEquals(live, models.presenting(HEAD, forwarding))

        Files.writeString(
            credentials,
            """{"claudeAiOauth":{"accessToken":"native-token","expiresAt":${NOW - 1}}}""",
        )
        assertNotEquals(live, models.presenting(HEAD, forwarding), "the native login expiring is a change")
    }

    /** The probe reports Anthropic's refusal on the login it asked with ([splice.models.list.HeldLogin.refused]). */
    @Test
    fun `a refused account is tried last until it holds another token, and the recheck sees it move both ways`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "first", "revoked-token", expiresAt = NOW + 60_000, addedAt = 1)
        add(tmp, "second", "live-token", expiresAt = NOW + 60_000, addedAt = 2)
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        val models = EndpointModels(added = headers)
        val before = models.presenting(HEAD, forwarding)
        headers.of(HEAD).first().refused()
        assertEquals(listOf("Bearer live-token", "Bearer revoked-token"), tried(headers))
        val passedOn = models.presenting(HEAD, forwarding)
        assertNotEquals(before, passedOn, "learning the refusal moves the account tried first")
        assertEquals(passedOn, models.presenting(HEAD, forwarding), "and the next recheck finds it where it was")
        add(tmp, "first", "signed-in-again-token", expiresAt = NOW + 60_000, addedAt = 1)
        assertEquals(listOf("Bearer signed-in-again-token", "Bearer live-token"), tried(headers))
        assertNotEquals(passedOn, models.presenting(HEAD, forwarding), "signed in again, it is tried first again")
    }

    @Test
    fun `with every live account refused, each is still tried, and one renewed is a change the recheck sees`(
        @TempDir tmp: Path,
    ) {
        add(tmp, "first", "revoked-token", expiresAt = NOW + 60_000, addedAt = 1)
        add(tmp, "second", "other-revoked-token", expiresAt = NOW + 60_000, addedAt = 2)
        add(tmp, "third", "dead-token", expiresAt = NOW - 1, addedAt = 3)
        val headers = AddedLoginHeaders(tmp, now = WallClock { NOW })
        val models = EndpointModels(added = headers)
        headers.of(HEAD).forEach { it.refused() }
        assertEquals(listOf("Bearer revoked-token", "Bearer other-revoked-token"), tried(headers))
        val refused = models.presenting(HEAD, forwarding)
        add(tmp, "first", "renewed-token", expiresAt = NOW + 120_000, addedAt = 1)
        assertNotEquals(refused, models.presenting(HEAD, forwarding), "the first account renewed is asked again")
    }
}
