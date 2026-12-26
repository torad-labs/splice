// NEW: V4-129 (FEATURES.md 4.5) — the login copies an earlier splice saved under a label. Splice saves no new copy and
// puts none back; a rename moves one, and a label names Claude Code's own login only when the credentials match. The
// cases for `splice login <claude-head> --label`, which saved and switched logins, went with that code (Dec 24, 2026):
// nothing had called it since a console sign-in began adding an account instead.
package splice.client

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.CredentialKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ClaudeLoginsTest {

    @TempDir
    lateinit var home: Path

    private val store by lazy { home.resolve("store").createDirectories() }
    private val logins by lazy { ClaudeLogins(storeDir = store) }

    private fun saved(label: String, bytes: String, record: String? = null) {
        store.resolve("$label.credentials.json").writeText(bytes)
        record?.let { store.resolve("$label.account.json").writeText(it) }
    }

    private fun stored(label: String): String = store.resolve("$label.credentials.json").readText()

    @Test
    fun `renaming a saved copy moves its bytes and its record, and leaves another selected login`() {
        val record = """{"accountUuid":"old-account","emailAddress":"old@synthetic","stale":true}"""
        saved("old", "synthetic-old-bytes", record)
        saved("other", "synthetic-other-bytes")
        store.resolve("selected").writeText("other")

        assertEquals(ClaudeLoginResult.Ok, logins.relabel("old", "new"))

        assertEquals("other", logins.selected())
        assertEquals(listOf("new", "other"), logins.labels())
        assertEquals("synthetic-old-bytes", stored("new"))
        assertEquals("synthetic-other-bytes", stored("other"))
        assertEquals(record, store.resolve("new.account.json").readText())
        assertFalse(store.resolve("old.account.json").exists())
        if (Files.getFileStore(home).supportsFileAttributeView("posix")) {
            for (file in listOf("new.credentials.json", "new.account.json")) {
                val mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(store.resolve(file)))
                assertEquals("rw-------", mode, file)
            }
        }
    }

    @Test
    fun `saved rename preserves a selected legacy copy without inventing an account record`() {
        val bytes = """{"claudeAiOauth":{"accessToken":"synthetic-legacy"}}"""
        saved("old", bytes)
        store.resolve("selected").writeText("old")
        assertEquals(ClaudeLoginResult.Ok, logins.relabel("old", "new"))
        assertEquals("new", logins.selected())
        assertEquals(bytes, stored("new"))
        assertFalse(store.resolve("new.account.json").exists())
        val digest = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer synthetic-legacy")))
        assertEquals("new", logins.labelForCredential(digest))
        assertTrue(logins.relabel("new", "../escape") is ClaudeLoginResult.Refused)
        assertEquals(bytes, stored("new"))
    }

    @Test
    fun `a rename of an unknown label, or onto one in use, is refused and moves nothing`() {
        saved("work", "work-bytes")
        saved("home", "home-bytes")

        assertTrue(logins.relabel("ghost", "new") is ClaudeLoginResult.Refused)
        assertTrue(logins.relabel("work", "home") is ClaudeLoginResult.Refused)

        assertEquals(listOf("home", "work"), logins.labels())
        assertEquals("work-bytes", stored("work"))
        assertEquals("home-bytes", stored("home"))
    }

    @Test
    fun `an absent store has no labels and no selection`() {
        val absent = ClaudeLogins(storeDir = home.resolve("absent"))
        assertEquals(emptyList<String>(), absent.labels())
        assertEquals(null, absent.selected())
    }
}
