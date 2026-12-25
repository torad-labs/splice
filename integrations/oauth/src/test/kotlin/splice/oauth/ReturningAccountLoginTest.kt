// A sign-in that comes back as an account the command already holds, and one that lands while the login it renews is
// being refreshed: one account keeps one login, and the login a person just finished is the one that stands.
package splice.oauth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.upstream.credentials.CredentialLock
import java.nio.file.Files
import java.nio.file.Path

class ReturningAccountLoginTest {

    @TempDir
    lateinit var dir: Path

    private val kind = AuthKind.ChatgptOAuth
    private val store = OAuthAccountFiles()
    private val printed = StringBuilder()
    private val loginIo = LoginIo(TerminalOutput { printed.appendLine(it) })
    private val primary: Path get() = dir.resolve("codex.json")

    @BeforeEach
    fun signInFirst() {
        Files.writeString(primary, tokens("first-token", "first-account"))
    }

    @Test
    fun `an automatic add of an account held under another label renews that login`() {
        val work = store.writeLabeled(kind, primary, "work", json(tokens("old-token", "second-account")))
        val account = login("auto")

        assertTrue(persist(tokens("new-token", "second-account"), account), printed.toString())

        assertEquals(listOf("primary", "work"), labels())
        assertEquals("work", account.persistedLabel())
        assertTrue(Files.readString(work).contains("new-token"))
        assertTrue(printed.contains("already added as 'work'"), printed.toString())
        assertFalse(printed.contains("second-account"), printed.toString())
    }

    @Test
    fun `an account the command already holds is not filed again under a chosen label`() {
        store.writeLabeled(kind, primary, "work", json(tokens("old-token", "second-account")))

        for (held in listOf("first-account", "second-account")) {
            val account = login("extra")
            assertFalse(persist(tokens("new-token", held), account))
            assertEquals(OAuthLoginRefusal.ALREADY_THERE, account.refusalKind())
            assertFalse(account.refusal().orEmpty().contains(held))
        }

        assertEquals(listOf("primary", "work"), labels())
    }

    @Test
    fun `an account no login holds is added beside the others`() {
        store.writeLabeled(kind, primary, "work", json(tokens("old-token", "second-account")))

        assertTrue(persist(tokens("new-token", "third-account"), login("auto")), printed.toString())

        assertEquals(listOf("primary", "derived", "work"), labels())
    }

    @Test
    fun `two accounts whose sign-ins derive one label each keep their own login`() {
        val first = login("auto")
        assertTrue(persist(tokens("colleague-token", "workspace/colleague"), first), printed.toString())
        val second = login("auto")
        assertTrue(persist(tokens("own-token", "workspace/me"), second), printed.toString())
        assertTrue(persist(tokens("third-token", "workspace/third"), login("extra")), printed.toString())

        assertEquals("derived", first.persistedLabel())
        assertEquals("derived-2", second.persistedLabel())
        assertEquals(listOf("primary", "derived-2", "derived", "extra"), labels())
        val pool = store.poolDir(kind, primary)
        assertTrue(Files.readString(pool.resolve("derived.json")).contains("colleague-token"))
        assertTrue(Files.readString(pool.resolve("derived-2.json")).contains("own-token"))
    }

    @Test
    fun `a labelled sign-in lands over a refresh already in flight`(): Unit = runBlocking {
        val work = store.writeLabeled(kind, primary, "work", json(tokens("old-token", "second-account")))
        val posted = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val refresh = launch {
            CredentialLock.withLock(work) {
                posted.complete(Unit)
                answer.await()
                store.writeLabeled(kind, primary, "work", json(tokens("rotated-token", "second-account")))
            }
        }
        posted.await()
        val signIn = launch(start = CoroutineStart.UNDISPATCHED) {
            assertTrue(loginIo.persistIfSignedIn(primary, tokens("new-token", "third-account"), login("work")))
        }
        answer.complete(Unit)
        refresh.join()
        signIn.join()

        val saved = json(Files.readString(work)).getValue("tokens").jsonObject
        assertEquals("new-token", saved.getValue("access_token").jsonPrimitive.content)
    }

    private fun login(label: String): OAuthLoginAccount = store.loginAccount(
        kind,
        primary,
        label,
        OAuthAccountLabel { signedIn -> signedIn?.let { "derived" } },
        OAuthAccountIdentity { signedIn ->
            signedIn["tokens"]?.jsonObject?.get("account_id")?.jsonPrimitive?.content
        },
    )

    private fun persist(authJson: String, account: OAuthLoginAccount): Boolean =
        runBlocking { loginIo.persistIfSignedIn(primary, authJson, account) }

    private fun labels(): List<String> = store.discover(kind, primary, LogSink {}).map { it.label }

    private fun tokens(access: String, accountId: String): String =
        """{"tokens":{"access_token":"$access","account_id":"$accountId"}}"""

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
