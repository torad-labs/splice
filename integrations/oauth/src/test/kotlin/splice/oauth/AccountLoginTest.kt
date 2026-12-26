package splice.oauth

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class AccountLoginTest {

    @TempDir
    lateinit var dir: Path

    private val loginIo = LoginIo(TerminalOutput {})

    private fun persist(path: Path, authJson: String, account: OAuthLoginAccount): Boolean =
        runBlocking { loginIo.persistIfSignedIn(path, authJson, account) }

    @Test
    fun `two same-kind primaries in one directory own separate pools`() {
        val codex = dir.resolve("codex.json")
        val work = dir.resolve("codex-work.json")
        Files.writeString(codex, "{}")
        Files.writeString(work, "{}")
        val store = OAuthAccountFiles()
        store.writeLabeled(AuthKind.ChatgptOAuth, codex, "backup", JsonObject(emptyMap()))
        assertEquals(
            listOf("primary", "backup"),
            store.discover(AuthKind.ChatgptOAuth, codex, LogSink {}).map { it.label },
        )
        assertEquals(listOf("primary"), store.discover(AuthKind.ChatgptOAuth, work, LogSink {}).map { it.label })
        assertTrue(Files.exists(dir.resolve("chatgpt-oauth/codex.json/backup.json")))
        val bare = dir.resolve("codex")
        Files.writeString(bare, "{}")
        val bareLabels = store.discover(AuthKind.ChatgptOAuth, bare, LogSink {}).map { it.label }
        assertEquals(listOf("primary"), bareLabels, "codex and codex.json are different primaries")
    }

    @Test
    fun `first login keeps the provider native legacy primary`() {
        val primary = dir.resolve("grok.json")
        val account = OAuthAccountFiles().loginAccount(AuthKind.GrokOAuth, primary, requestedLabel = null)
        val providerJson = """{"tokens":{"access_token":"primary-secret"},"expires":123}"""

        assertTrue(persist(primary, providerJson, account))

        assertTrue(account.primary)
        assertEquals(providerJson, Files.readString(primary))
        val onDisk = Json.parseToJsonElement(Files.readString(primary)).jsonObject
        assertFalse("splice_auth_kind" in onDisk)
        assertFalse("splice_account_label" in onDisk)
    }

    @Test
    fun `labeled login writes metadata beside the untouched primary`() {
        val primary = dir.resolve("kimi.json")
        val original = """{"access_token":"primary-secret"}"""
        Files.writeString(primary, original)
        val account = OAuthAccountFiles().loginAccount(AuthKind.KimiOAuth, primary, "work")
        val providerJson = """{"access_token":"backup-secret","refresh_token":"rotating"}"""

        assertTrue(persist(primary, providerJson, account))

        assertEquals(original, Files.readString(primary))
        val target = dir.resolve("kimi-oauth/kimi.json/work.json")
        val onDisk = Json.parseToJsonElement(Files.readString(target)).jsonObject
        assertEquals("backup-secret", onDisk["access_token"]?.jsonPrimitive?.content)
        assertEquals("kimi-oauth", onDisk["splice_auth_kind"]?.jsonPrimitive?.content)
        assertEquals("work", onDisk["splice_account_label"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a labeled login cannot create a pool without its primary`() {
        val failure = assertThrows<OAuthAccountRefused> {
            OAuthAccountFiles().loginAccount(AuthKind.GrokOAuth, dir.resolve("grok.json"), "work")
        }

        assertTrue(failure.reason.contains("no first login yet"))
    }

    @Test
    fun `a second unlabeled login rewrites the primary instead of stranding it`() {
        val primary = dir.resolve("codex.json")
        Files.writeString(primary, """{"tokens":{"access_token":"revoked-primary"}}""")
        val account = OAuthAccountFiles().loginAccount(AuthKind.ChatgptOAuth, primary, requestedLabel = null)
        val replacement = """{"tokens":{"access_token":"replacement-primary"}}"""

        assertTrue(persist(primary, replacement, account))

        assertTrue(account.primary)
        assertEquals(replacement, Files.readString(primary))
        assertFalse(Files.exists(dir.resolve("chatgpt-oauth")))
    }

    @Test
    fun `labels ending in the quota suffix are refused before login`() {
        val primary = dir.resolve("grok.json")
        Files.writeString(primary, "{}")

        val failure = assertThrows<OAuthAccountRefused> {
            OAuthAccountFiles().loginAccount(AuthKind.GrokOAuth, primary, "work-quota")
        }

        assertEquals("OAuth account labels must not end in -quota", failure.reason)
    }

    @Test
    fun `auto cannot be persisted as a literal account label`() {
        val primary = dir.resolve("grok.json")
        val store = OAuthAccountFiles()
        Files.writeString(primary, "{}")

        val failure = assertThrows<OAuthAccountRefused> {
            store.writeLabeled(AuthKind.GrokOAuth, primary, "auto", JsonObject(emptyMap()))
        }

        assertEquals("OAuth account label auto is reserved for derived labels", failure.reason)
        assertFalse(Files.exists(store.poolDir(AuthKind.GrokOAuth, primary).resolve("auto.json")))
    }

    @Test
    fun `retained quota cannot be inherited by a reused automatic or explicit label`() {
        val primary = dir.resolve("grok.json")
        val store = OAuthAccountFiles()
        val pool = store.poolDir(AuthKind.GrokOAuth, primary)
        Files.writeString(primary, "{}")
        Files.createDirectories(pool)
        Files.writeString(pool.resolve("grok-2-quota.json"), "{}")

        val automatic = store.loginAccount(AuthKind.GrokOAuth, primary, "auto")
        val explicit = store.loginAccount(AuthKind.GrokOAuth, primary, "grok-2")

        assertEquals("grok-3", automatic.resolvedLabel())
        assertEquals("grok-2", explicit.resolvedLabel())
        assertTrue(persist(primary, """{"tokens":{"access_token":"synthetic-grok"}}""", explicit))
        assertTrue(Files.exists(pool.resolve("grok-2.json")))
        val archive = requireNotNull(explicit.setAsideQuota())
        assertTrue(archive.fileName.toString().startsWith("grok-2-quota.json.orphaned-"))
        assertEquals("{}", Files.readString(archive))
        assertFalse(Files.exists(pool.resolve("grok-2-quota.json"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `dangling quota reserves ordinals before login and preserves the kimi device identity`() {
        val store = OAuthAccountFiles()
        for (kind in listOf(AuthKind.GrokOAuth, AuthKind.KimiOAuth)) {
            val base = kind.wire.removeSuffix("-oauth")
            val primary = dir.resolve("$base.json")
            Files.writeString(primary, "{}")
            val pool = Files.createDirectories(store.poolDir(kind, primary))
            Files.createSymbolicLink(pool.resolve("$base-2-quota.json"), dir.resolve("$base-gone"))
            Files.createSymbolicLink(pool.resolve("$base-3.json"), primary)
            Files.createSymbolicLink(pool.resolve("$base-4.json"), dir.resolve("$base-gone-credential"))
            val explicit = store.loginAccount(kind, primary, "$base-2")
            val account = store.loginAccount(kind, primary, "auto")
            assertEquals("$base-5", account.resolvedLabel())
            assertFalse(account.tokenDerivedLabel)
            assertEquals("$base-2", explicit.resolvedLabel())
            val payload = if (kind == AuthKind.GrokOAuth) {
                """{"tokens":{"access_token":"synthetic"}}"""
            } else {
                """{"access_token":"synthetic"}"""
            }
            assertTrue(persist(primary, payload, explicit))
            val archived = requireNotNull(explicit.setAsideQuota())
            assertTrue(Files.isSymbolicLink(archived))
            assertEquals(dir.resolve("$base-gone"), Files.readSymbolicLink(archived))
            assertFalse(Files.exists(dir.resolve("$base-gone"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(pool.resolve("$base-2-quota.json"), LinkOption.NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `default labels are stable non PII and ordinals reuse the first gap`() {
        val first = OAuthAccountLabels.chatGpt("Plus", "private-account-id")
        val second = OAuthAccountLabels.chatGpt("Plus", "private-account-id")

        assertEquals(first, second)
        assertTrue(first.matches(Regex("plus-[0-9a-f]{8}")))
        assertFalse(first.contains("private-account-id"))
        assertEquals("grok-3", OAuthAccountLabels.ordinal(AuthKind.GrokOAuth, setOf("grok-2", "grok-4")))
    }
}
