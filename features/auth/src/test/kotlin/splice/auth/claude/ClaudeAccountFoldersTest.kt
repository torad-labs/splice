// the Claude half of failover within one provider (each provider gets a
// head, each head can have multiple subscriptions; heads are templates, and the console probes
// each account's usage). An account added beyond the caller's own Claude Code sign-in lives in a splice-owned folder
// under its head, in Claude Code's own file format, so splice is that credential's only user and only refresher.
// The sign-in runs in a PENDING folder: an account already in this head's pool is refused there and nothing existing
// is written, which is what keeps one place's sign-in out of another's folder.
package splice.auth.claude

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.OWN_SIGN_IN_LABEL
import splice.accounts.claude.ClaudeAccountIdentity
import splice.core.auth.CredentialKey
import splice.core.auth.RefreshAttempt
import splice.upstream.Waiter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

private const val HEAD = "claude-splice"
private const val OTHER_HEAD = "claude"

class ClaudeAccountFoldersTest {
    @TempDir
    lateinit var state: Path

    private fun folders(): ClaudeAccountFolders = ClaudeAccountFolders(state)

    private suspend fun signIn(
        head: String,
        label: String,
        uuid: String,
        email: String?,
        token: String = "synthetic-$label",
    ) {
        val pending = folders().pending(head, label)
        Files.createDirectories(pending.directory)
        write(pending.directory, uuid, email, token)
        assertTrue(folders().land(pending) is ClaudeAccountLanding.Added, "$label landed")
    }

    private fun write(directory: Path, uuid: String, email: String?, token: String, expiresAt: Long = FAR_FUTURE) {
        Files.writeString(
            directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"synthetic-refresh","expiresAt":$expiresAt,""" +
                """"scopes":["user:inference","user:profile"]}}""",
        )
        val shown = email?.let { ""","emailAddress":"$it"""" } ?: ""
        Files.writeString(directory.resolve(".claude.json"), """{"oauthAccount":{"accountUuid":"$uuid"$shown}}""")
        val digest = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")))
        ClaudeCredentialProfiles(state, {}).observed(digest, ClaudeAccountIdentity(uuid, email))
    }

    @Test
    fun `an added account is one owner-only folder under its head, listed oldest first`() = runTest {
        signIn(HEAD, "work", "uuid-work", "work@synthetic")
        signIn(HEAD, "home", "uuid-home", "home@synthetic")

        val accounts = folders().accounts(HEAD)
        assertEquals(listOf("work", "home"), accounts.map { it.label }, "added order, oldest first")
        assertEquals(listOf("uuid-work", "uuid-home"), accounts.map { it.identity?.uuid })
        assertEquals("work@synthetic", accounts.first().identity?.email)
        assertEquals("synthetic-work", folders().token(HEAD, "work"))
        val owner = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        assertEquals(owner, Files.getPosixFilePermissions(accounts.first().credentials))
    }

    @Test
    fun `a display name never changes the stored login's selector`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        folders().relabel(HEAD, "work", "Work Team 東京")
        val saved = folders().accounts(HEAD).single()
        assertEquals("Work Team 東京", saved.displayName)
        assertEquals("work", saved.label)
        assertEquals("synthetic-work", folders().token(HEAD, "work"))
    }

    @Test
    fun `a head reads only its own accounts`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        signIn(OTHER_HEAD, "other", "uuid-other", null)

        assertEquals(listOf("work"), folders().accounts(HEAD).map { it.label })
        assertEquals(listOf("other"), folders().accounts(OTHER_HEAD).map { it.label })
        assertNull(folders().token(HEAD, "other"), "another head's account is not this head's")
    }

    @Test
    fun `an account already in this head's pool is refused, and no existing folder is written`() = runTest {
        signIn(HEAD, "work", "uuid-work", "work@synthetic")
        val before = Files.readString(folders().accounts(HEAD).single().credentials)

        val pending = folders().pending(HEAD, "again")
        Files.createDirectories(pending.directory)
        write(pending.directory, "uuid-work", "work@synthetic", "synthetic-again")
        val landing = folders().land(pending)

        assertTrue(landing is ClaudeAccountLanding.AlreadyAdded, "the same account twice is refused")
        assertEquals("work", (landing as ClaudeAccountLanding.AlreadyAdded).label)
        assertEquals(listOf("work"), folders().accounts(HEAD).map { it.label })
        assertEquals(before, Files.readString(folders().accounts(HEAD).single().credentials), "untouched")
        assertFalse(Files.exists(pending.directory), "the pending folder is gone")
    }

    @Test
    fun `the same account may be added to another head`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)

        signIn(OTHER_HEAD, "work", "uuid-work", null)

        assertEquals("uuid-work", folders().accounts(OTHER_HEAD).single().identity?.uuid)
    }

    @Test
    fun `signing in again under an existing label replaces that account's own folder and keeps one entry`() = runTest {
        signIn(HEAD, "work", "uuid-work", "work@synthetic")

        signIn(HEAD, "work", "uuid-work", "work@synthetic", token = "synthetic-renewed")

        assertEquals(listOf("work"), folders().accounts(HEAD).map { it.label })
        assertEquals("synthetic-renewed", folders().token(HEAD, "work"))
    }

    @Test
    fun `a removed account is gone, and removing twice says so`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)

        assertEquals(ClaudeAccountRemoval.Removed, folders().remove(HEAD, "work"))

        assertEquals(ClaudeAccountRemoval.NotFound, folders().remove(HEAD, "work"))
        assertEquals(emptyList<String>(), folders().accounts(HEAD).map { it.label })
        assertNull(folders().token(HEAD, "work"), "its credential cannot be read again")
    }

    /** A renewal of [label] whose token request is on the wire: it reports [asked] and waits for [answered]. */
    private fun renewing(label: String, asked: CompletableDeferred<Unit>, answered: CompletableDeferred<Unit>) =
        ClaudeFolderAuth(
            state.resolve("claude-accounts").resolve(HEAD).resolve(label),
            refresh = ClaudeTokenRefresh {
                asked.complete(Unit)
                answered.await()
                RefreshAttempt.Granted(ClaudeRefreshedTokens("synthetic-rotated", "synthetic-next", FAR_FUTURE))
            },
        )

    @Test
    fun `an account removed while its token is being renewed stays removed`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val renewal = async { renewing("work", asked, answered).refresh() }
        asked.await()

        val removal = async { folders().remove(HEAD, "work") }
        yield()
        answered.complete(Unit)

        renewal.await()
        assertEquals(ClaudeAccountRemoval.Removed, removal.await())
        assertEquals(emptyList<String>(), folders().accounts(HEAD).map { it.label })
        assertNull(folders().token(HEAD, "work"), "the renewal did not bring the login back")
    }

    @Test
    fun `a sign-in filed while the old token is being renewed is the one that stays`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        val asked = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        val renewal = async { renewing("work", asked, answered).refresh() }
        asked.await()

        val again = async { signIn(HEAD, "work", "uuid-work", null, token = "synthetic-signed-in-again") }
        yield()
        answered.complete(Unit)

        renewal.await()
        again.await()
        assertEquals("synthetic-signed-in-again", folders().token(HEAD, "work"))
    }

    /** Lands a finished sign-in that no profile is on file for, with [profile] as Anthropic's answer to each read. */
    private suspend fun TestScope.landUnproved(profile: ClaudeProfileCall): ClaudeAccountLanding {
        val identities = ClaudeIdentityRefresh(
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            ClaudeCredentialProfiles(state, {}),
            profile,
            {},
            waiter = Waiter { },
        )
        val folders = ClaudeAccountFolders(state, profileRefresh = identities)
        val pending = folders.pending(HEAD, "work")
        Files.createDirectories(pending.directory)
        Files.writeString(
            pending.directory.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"synthetic-new","refreshToken":"synthetic","expiresAt":$FAR_FUTURE}}""",
        )
        Files.writeString(pending.directory.resolve(".claude.json"), "{}")
        folders.verify(pending)
        return folders.land(pending)
    }

    @Test
    fun `a finished sign-in is filed when Anthropic answers whose it is on a later ask`() = runTest {
        var reads = 0
        val landing = landUnproved {
            if (++reads < 3) throw IOException("synthetic busy provider")
            ClaudeAccountIdentity("uuid-work", null)
        }

        assertEquals(ClaudeAccountLanding.Added("work"), landing)
        assertEquals("uuid-work", folders().accounts(HEAD).single().identity?.uuid)
    }

    @Test
    fun `a sign-in Anthropic never answers for is not blamed on the sign-in`() = runTest {
        val busy = landUnproved { throw IOException("synthetic busy provider") }
        assertTrue((busy as ClaudeAccountLanding.Unreadable).why.startsWith("Anthropic did not answer"), busy.why)
    }

    @Test
    fun `a sign-in whose profile names no account says so`() = runTest {
        assertEquals(ClaudeAccountLanding.Unreadable("the sign-in recorded no account"), landUnproved { null })
    }

    @Test
    fun `a remove takes only the label it names, and never the caller's own sign-in`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        signIn(HEAD, "personal", "uuid-personal", null)
        signIn(OTHER_HEAD, "work", "uuid-work", null)

        assertEquals(
            ClaudeAccountRemoval.OwnSignIn,
            folders().remove(HEAD, OWN_SIGN_IN_LABEL),
            "that label is the person's real Claude Code login, which splice has never held",
        )
        assertEquals(ClaudeAccountRemoval.NotFound, folders().remove(HEAD, "../escape"))
        assertEquals(ClaudeAccountRemoval.Removed, folders().remove(HEAD, "work"))

        assertEquals(listOf("personal"), folders().accounts(HEAD).map { it.label }, "the sibling label is untouched")
        assertEquals(listOf("work"), folders().accounts(OTHER_HEAD).map { it.label }, "and so is the other command's")
    }

    @Test
    fun `an unreadable folder is left out and named, never guessed at`() = runTest {
        signIn(HEAD, "work", "uuid-work", null)
        val broken = state.resolve("claude-accounts").resolve(HEAD).resolve("broken")
        Files.createDirectories(broken)
        Files.writeString(broken.resolve(".credentials.json"), "{not json")

        val accounts = folders().accounts(HEAD)
        assertEquals(listOf("work", "broken"), accounts.map { it.label }, "the broken label keeps its own row, last")
        assertNull(accounts.last().identity, "with no identity until it is signed in again")
        assertEquals("this sign-in is unreadable; sign in again", accounts.last().refusal)
        assertNull(accounts.first().refusal, "and the working login carries no refusal of someone else's")
    }

    @Test
    fun `an account never prints its token`() = runTest {
        signIn(HEAD, "work", "uuid-work", null, token = "synthetic-secret")

        assertFalse(folders().accounts(HEAD).single().toString().contains("synthetic-secret"))
    }
}

private const val FAR_FUTURE = 4_000_000_000_000L
