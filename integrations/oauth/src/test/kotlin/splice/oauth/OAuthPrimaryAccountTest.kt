// NEW: Oct 10, 2026 — the first account of an OAuth command is renamed and removed like the accounts added after it:
// a rename stores a name beside the pool and never touches the credential, a remove deletes splice's own file, and a
// file the provider config shares with the vendor's CLI keeps its refusal.
package splice.oauth

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.topology.AuthKind
import java.nio.file.Files
import java.nio.file.Path

class OAuthPrimaryAccountTest {
    private val kind = AuthKind.ChatgptOAuth
    private val first = OAuthPrimaryAccount()

    /** splice's own first file for [kind] under [home]: the default the provider config falls back to. */
    private fun own(home: Path): Path = home.resolve(".config/splice/auth/codex.json").also {
        Files.createDirectories(it.parent)
        Files.writeString(it, """{"access_token":"secret"}""")
    }

    @Test
    fun `a rename names the first account and leaves its credential byte for byte`(@TempDir home: Path) {
        UserHome.within(home) {
            val file = own(home)
            assertNull(first.name(kind, file))
            first.rename(kind, file, "work")
            assertEquals("work", first.name(kind, file))
            assertEquals("""{"access_token":"secret"}""", Files.readString(file))
        }
    }

    @Test
    fun `a display name is text for every registered OAuth kind, never a credential selector`(@TempDir home: Path) {
        val file = own(home)
        for (scheme in splice.core.topology.AuthKindRegistry.knownKinds().filterIsInstance<AuthKind.OAuth>()) {
            first.rename(scheme, file, "  Work Team 東京  ")
            assertEquals("Work Team 東京", OAuthPrimaryAccount().name(scheme, file))
            for (bad in listOf("a".repeat(49), "a\nb", "../other", "   ")) {
                assertThrows<OAuthAccountRefused> { first.rename(scheme, file, bad) }
            }
            assertEquals("Work Team 東京", first.name(scheme, file))
            assertEquals("""{"access_token":"secret"}""", Files.readString(file))
        }
    }

    @Test
    fun `an added login keeps its selector, credential and quota after a display edit`(
        @TempDir home: Path,
    ): Unit = runBlocking {
        val file = own(home)
        val files = OAuthAccountFiles()
        val dir = Files.createDirectories(files.poolDir(kind, file))
        val added = Files.writeString(dir.resolve("backup.json"), "{}")
        val quota = Files.writeString(dir.resolve("backup-quota.json"), "quota")
        first.rename(kind, file, "backup", "backup")
        assertThrows<OAuthAccountRefused> { first.rename(kind, file, " primary ", "backup") }
        assertEquals("backup", first.name(kind, added, "backup"))
        first.rename(kind, file, "Other Team", "backup")
        assertEquals("Other Team", OAuthPrimaryAccount().name(kind, added, "backup"))
        assertNull(first.name(kind, file))
        assertEquals("{}", Files.readString(added))
        assertEquals("quota", Files.readString(quota))
        assertThrows<OAuthAccountRefused> { first.rename(kind, file, "No move", "../x") }
        assertTrue(files.remove(kind, file, "backup"))
        assertNull(first.name(kind, added, "backup"))
    }

    @Test
    fun `a missing primary cannot be named for a later login`(@TempDir home: Path) {
        val file = home.resolve("missing.json")
        assertThrows<OAuthAccountRefused> { first.rename(kind, file, "Other Team") }
        assertNull(first.name(kind, file))
    }

    @Test
    fun `a rename to an added account's name or an unsafe name is refused`(@TempDir home: Path) {
        UserHome.within(home) {
            val file = own(home)
            val pool = OAuthAccountFiles().poolDir(kind, file)
            Files.createDirectories(pool)
            Files.writeString(pool.resolve("backup.json"), "{}")
            assertThrows<OAuthAccountRefused> { first.rename(kind, file, "backup") }
            assertThrows<OAuthAccountRefused> { first.rename(kind, file, "../x") }
            assertNull(first.name(kind, file))
        }
    }

    @Test
    fun `removing splice's own first account deletes its file and its name`(@TempDir home: Path): Unit = runBlocking {
        UserHome.within(home) {
            val file = own(home)
            first.rename(kind, file, "work")
            assertFalse(first.shared(kind, file))
            assertTrue(first.remove(kind, file))
            assertFalse(Files.exists(file))
            assertNull(first.name(kind, file))
        }
    }

    @Test
    fun `a first file the config shares with the vendor's CLI is refused and kept`(
        @TempDir home: Path,
    ): Unit = runBlocking {
        UserHome.within(home) {
            val shared = home.resolve(".codex/auth.json")
            Files.createDirectories(shared.parent)
            Files.writeString(shared, """{"tokens":{}}""")
            assertTrue(first.shared(kind, shared))
            assertThrows<OAuthAccountRefused> { first.remove(kind, shared) }
            assertEquals("""{"tokens":{}}""", Files.readString(shared))
            first.rename(kind, shared, "personal")
            assertEquals("personal", first.name(kind, shared), "a shared first account can still be named")
            assertEquals("""{"tokens":{}}""", Files.readString(shared))
        }
    }
}
