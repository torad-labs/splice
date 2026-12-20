package splice.oauth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.AuthKind
import splice.oauth.kimi.LoginKimi
import splice.provider.kimi.KimiDeviceIdentity
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class KimiAccountLoginTest {
    @TempDir
    lateinit var dir: Path

    private fun persist(path: Path, authJson: String, account: OAuthLoginAccount): Boolean =
        SignInPersistence().persist(path, authJson, account)

    private fun release(account: OAuthLoginAccount?) = SignInPersistence().release(account)

    @Test
    fun `dangling quota reserves the next ordinal and preserves the kimi device identity`() {
        val store = OAuthAccountFiles()
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val pool = Files.createDirectories(store.poolDir(AuthKind.KimiOAuth, primary))
        Files.createSymbolicLink(pool.resolve("kimi-2-quota.json"), dir.resolve("kimi-gone"))
        Files.createSymbolicLink(pool.resolve("kimi-3.json"), primary)
        Files.createSymbolicLink(pool.resolve("kimi-4.json"), dir.resolve("kimi-gone-credential"))
        val explicit = store.loginAccount(AuthKind.KimiOAuth, primary, "kimi-2")
        val account = store.loginAccount(AuthKind.KimiOAuth, primary, "auto")
        assertEquals("kimi-5", account.resolvedLabel())
        assertFalse(account.tokenDerivedLabel)
        assertEquals("kimi-2", explicit.resolvedLabel())
        assertTrue(persist(primary, """{"access_token":"synthetic"}""", explicit))
        val archived = requireNotNull(explicit.setAsideQuota())
        assertTrue(Files.isSymbolicLink(archived))
        assertEquals(dir.resolve("kimi-gone"), Files.readSymbolicLink(archived))
        assertFalse(Files.exists(dir.resolve("kimi-gone"), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(pool.resolve("kimi-2-quota.json"), LinkOption.NOFOLLOW_LINKS))

        val spec = LoginKimi().spec("kimi", primary, "auto")
        val specAccount = requireNotNull(spec.account)
        assertTrue(persist(primary, """{"access_token":"kimi-secret"}""", specAccount))
        val persistedIdentity = KimiDeviceIdentity()
        assertEquals(persistedIdentity.headers(), spec.client.headers)
        assertTrue(Files.exists(pool.resolve("kimi-5.json")))
        assertFalse(Files.exists(pool.resolve("kimi-2-quota.json"), LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(pool.resolve("kimi-3.json")))
        assertTrue(Files.isSymbolicLink(pool.resolve("kimi-4.json")))
        assertEquals("{}", Files.readString(primary))
    }

    @Test
    fun `kimi auto labels use the next provider ordinal`() {
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val store = OAuthAccountFiles()
        store.writeLabeled(
            AuthKind.KimiOAuth,
            primary,
            "kimi-2",
            JsonObject(mapOf("access_token" to JsonPrimitive("old-secret"))),
        )
        val kimi = requireNotNull(LoginKimi().spec("kimi", primary, "auto").account)
        assertEquals("kimi-3", kimi.resolvedLabel())
        assertTrue(persist(primary, """{"access_token":"kimi-secret"}""", kimi))
        assertTrue(Files.exists(dir.resolve("kimi-oauth/kimi.json/kimi-3.json")))
        assertFalse(Files.exists(dir.resolve("kimi-oauth/kimi.json/auto.json")))
    }

    @Test
    fun `Kimi explicit labels lease the same namespace as automatic ordinals`() {
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val explicit = LoginKimi().spec("kimi", primary, "kimi-2")
        try {
            val automatic = LoginKimi().spec("kimi", primary, "auto")
            try {
                assertEquals("kimi-2", requireNotNull(explicit.account).resolvedLabel())
                assertEquals("kimi-3", requireNotNull(automatic.account).resolvedLabel())
            } finally {
                release(automatic.account)
            }
        } finally {
            release(explicit.account)
        }
    }

    /** V4-114 PIN (kt-no-atomic-in-data-class). OAuthLoginAccount carried two AtomicReferences
     *  inside a `data class`, so the generated members lied in both directions: `equals` ignores
     *  body properties, making two accounts with the same FIELDS interchangeable when their leases
     *  are not; and `copy()` does not carry a body property at all, so a copy silently dropped the
     *  lease its own `check(compareAndSet(null, lease))` uniqueness relies on. Both assertions FAIL
     *  on the old shape — the first was `true` (data equality) and the second did not throw. */
    @Test
    fun `an OAuth login account is an identity and cannot be re-planned once it holds a lease`() {
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val spec = LoginKimi().spec("kimi", primary, "kimi-2")
        try {
            val account = requireNotNull(spec.account)
            assertNotEquals(
                account,
                OAuthLoginAccount(account.kind, account.primary, account.label),
                "the same fields are not the same login: one of these holds the lease",
            )
            val refused = assertThrows<IllegalStateException> { account.withReservedLabel("elsewhere") }
            assertEquals("re-plan an OAuth login account BEFORE it holds a reservation", refused.message)
        } finally {
            release(spec.account)
        }
    }

    @Test
    fun `Kimi explicit relogin replaces its credential while refusing a simultaneous owner`() {
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val store = OAuthAccountFiles()
        store.writeLabeled(
            AuthKind.KimiOAuth,
            primary,
            "work",
            JsonObject(mapOf("access_token" to JsonPrimitive("old-secret"))),
        )
        val first = LoginKimi().spec("kimi", primary, "work")
        try {
            val refused = assertThrows<OAuthAccountRefused> {
                LoginKimi().spec("kimi", primary, "work")
            }
            assertEquals("OAuth account label already has a login in progress", refused.reason)
            assertTrue(
                persist(
                    primary,
                    """{"access_token":"replacement-secret"}""",
                    requireNotNull(first.account),
                ),
            )
            val saved = Json.parseToJsonElement(
                Files.readString(store.poolDir(AuthKind.KimiOAuth, primary).resolve("work.json")),
            ).jsonObject
            assertEquals("replacement-secret", saved["access_token"]?.jsonPrimitive?.content)
        } finally {
            release(first.account)
        }
    }

    @Test
    fun `refused first automatic Kimi login creates no reservation directory`() {
        val primary = dir.resolve("kimi.json")
        val store = OAuthAccountFiles()

        val refused = assertThrows<OAuthAccountRefused> {
            LoginKimi().spec("kimi", primary, "auto")
        }

        assertTrue(refused.reason.contains("no first login yet"))
        assertFalse(Files.exists(store.poolDir(AuthKind.KimiOAuth, primary).resolve(".login-locks")))
    }

    @Test
    fun `concurrent Kimi automatic logins reserve distinct ordinals before device consent`() {
        val primary = dir.resolve("kimi.json")
        Files.writeString(primary, "{}")
        val first = LoginKimi().spec("kimi", primary, "auto")
        val second = LoginKimi().spec("kimi", primary, "auto")
        val firstAccount = requireNotNull(first.account)
        val secondAccount = requireNotNull(second.account)

        assertEquals(listOf("kimi-2", "kimi-3"), listOf(firstAccount.resolvedLabel(), secondAccount.resolvedLabel()))
        assertTrue(persist(primary, """{"access_token":"first-secret"}""", firstAccount))
        assertTrue(persist(primary, """{"access_token":"second-secret"}""", secondAccount))

        val pool = OAuthAccountFiles().poolDir(AuthKind.KimiOAuth, primary)
        val firstSaved = Json.parseToJsonElement(Files.readString(pool.resolve("kimi-2.json"))).jsonObject
        val secondSaved = Json.parseToJsonElement(Files.readString(pool.resolve("kimi-3.json"))).jsonObject
        assertEquals("first-secret", firstSaved["access_token"]?.jsonPrimitive?.content)
        assertEquals("second-secret", secondSaved["access_token"]?.jsonPrimitive?.content)
    }
}
