// NEW: V4-132 — DELETE and PATCH /api/auth/{head}/accounts/{label} (FEATURES.md §6) reach
// OAuthAccountFiles.remove/relabel. These tests exercise the filesystem contract directly: the
// primary is refused for both, a rename re-embeds splice_account_label so discovery's
// filename/label-match invariant survives the move, and a retained quota file moves with its
// credential.
package splice.oauth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshAttempt
import splice.core.auth.RefreshCall
import splice.core.topology.AuthKind
import splice.core.util.LogSink
import splice.provider.grok.GrokAuthProvider
import splice.provider.grok.GrokRefreshedTokens
import java.nio.file.Files
import java.nio.file.Path

class OAuthAccountFilesMutationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val kind = AuthKind.ChatgptOAuth

    private fun credential(label: String): JsonObject = buildJsonObject {
        put("access_token", JsonPrimitive("secret-$label"))
        put("splice_auth_kind", JsonPrimitive(kind.wire))
        put("splice_account_label", JsonPrimitive(label))
    }

    private fun write(dir: Path, label: String, quota: Boolean = false) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$label.json"), json.encodeToString(JsonObject.serializer(), credential(label)))
        if (quota) Files.writeString(dir.resolve("$label-quota.json"), "{}")
    }

    @Test
    fun `remove refuses the primary label`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")

        val thrown = assertThrows<OAuthAccountRefused> { files.remove(kind, primary, "primary") }
        assertTrue(thrown.reason.contains("primary account cannot be removed"))
    }

    @Test
    fun `remove deletes a labeled credential and its quota`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "plus-a", quota = true)

        val removed = files.remove(kind, primary, "plus-a")

        assertTrue(removed)
        assertFalse(Files.exists(dir.resolve("plus-a.json")))
        assertFalse(Files.exists(dir.resolve("plus-a-quota.json")))
    }

    @Test
    fun `remove of an unknown slot reports false, never throws`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")

        assertFalse(files.remove(kind, primary, "never-logged-in"))
    }

    @Test
    fun `relabel refuses the primary label`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")

        val thrown = assertThrows<OAuthAccountRefused> { files.relabel(kind, primary, "primary", "new-name") }
        assertTrue(thrown.reason.contains("primary account cannot be relabeled"))
    }

    @Test
    fun `relabel refuses an unknown label`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")

        val thrown = assertThrows<OAuthAccountRefused> { files.relabel(kind, primary, "plus-a", "plus-b") }
        assertTrue(thrown.reason.contains("no OAuth account labeled 'plus-a'"))
    }

    @Test
    fun `relabel refuses a collision with an already-labeled destination`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "plus-a")
        write(dir, "plus-b")

        val thrown = assertThrows<OAuthAccountRefused> { files.relabel(kind, primary, "plus-a", "plus-b") }
        assertTrue(thrown.reason.contains("already labeled 'plus-b'"))
    }

    @Test
    fun `relabel moves the credential and re-embeds the new label, which discovery then serves`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "plus-a", quota = true)

        val names = OAuthPrimaryAccount()
        names.rename(kind, primary, "Work Team", "plus-a")
        val destination = files.relabel(kind, primary, "plus-a", "plus-b")

        assertEquals(dir.resolve("plus-b.json"), destination)
        assertFalse(Files.exists(dir.resolve("plus-a.json")), "the old credential file must not remain")
        assertFalse(Files.exists(dir.resolve("plus-a-quota.json")), "the old quota file must move with it")
        assertTrue(Files.exists(dir.resolve("plus-b-quota.json")))
        val discovered = files.discover(kind, primary, LogSink {}).single { it.label == "plus-b" }
        assertTrue(discovered.credentialPresent)
        assertEquals("Work Team", OAuthPrimaryAccount().name(kind, discovered.credentialFile, discovered.label))
        assertFalse(Files.exists(dir.resolve("plus-a.name")))
        assertTrue(files.remove(kind, primary, "plus-b"))
        assertFalse(Files.exists(dir.resolve("plus-b.name")))
    }

    @Test
    fun `an occupied alias or invalid selector refuses the entire move before touching the login`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "work", quota = true)
        val names = OAuthPrimaryAccount()
        names.rename(kind, primary, "Work Team", "work")
        val other = Files.writeString(dir.resolve("other.name"), "Keep Me")

        for (target in listOf("other", "primary", "auto", "work-quota", "Work Team", "../away")) {
            assertThrows<OAuthAccountRefused> { files.relabel(kind, primary, "work", target) }
        }
        assertEquals("Keep Me", Files.readString(other))
        assertFalse(Files.exists(dir.resolve("other.json")))
        assertTrue(Files.exists(dir.resolve("work-quota.json")))
        val work = files.discover(kind, primary, LogSink {}).single { it.label == "work" }
        assertTrue(work.credentialPresent)
        assertEquals("Work Team", names.name(kind, work.credentialFile, work.label))
    }

    @Test
    fun `removing a signed-out slot removes its retained quota and name, not another login`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "work", quota = true)
        write(dir, "other", quota = true)
        OAuthPrimaryAccount().rename(kind, primary, "Old Team", "work")
        Files.delete(dir.resolve("work.json"))

        assertTrue(files.remove(kind, primary, "work"))
        assertFalse(Files.exists(dir.resolve("work.name")))
        assertFalse(files.remove(kind, primary, "work"))
        assertEquals(listOf("primary", "other"), files.discover(kind, primary, LogSink {}).map { it.label })
        assertTrue(Files.exists(dir.resolve("other-quota.json")))
    }

    @Test
    fun `relabel to the same label is a no-op move that still succeeds`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("chatgpt.json")
        val dir = files.poolDir(kind, primary)
        write(dir, "plus-a")

        val destination = files.relabel(kind, primary, "plus-a", "plus-a")

        assertEquals(dir.resolve("plus-a.json"), destination)
        assertTrue(Files.exists(dir.resolve("plus-a.json")))
    }

    // Review r6, finding 5: a refresh POSTs the account's refresh token, which the vendor spends, and writes the
    // rotated pair back to the file it read. A rename that lands during that POST must still end with the
    // renamed account holding the rotated pair, or its next refresh is refused and the person has to sign in
    // again, while the old label's file comes back holding the live tokens.
    @Test
    fun `a rename during the account's refresh keeps the rotated tokens under the new label`(
        @TempDir tmp: Path,
    ): Unit = runBlocking {
        val grok = AuthKind.GrokOAuth
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("grok.json")
        val work = duringRefresh(primary) { files.relabel(grok, primary, "work", "job") }

        val job = json.parseToJsonElement(Files.readString(files.poolDir(grok, primary).resolve("job.json")))
        assertEquals(
            "refresh-rotated",
            job.jsonObject["tokens"]?.jsonObject?.get("refresh_token")?.jsonPrimitive?.content,
            "the renamed account must hold the rotated refresh token, not the one the refresh spent",
        )
        assertFalse(Files.exists(work), "no credential file may remain under the old label")
        assertEquals(listOf("primary", "job"), files.discover(grok, primary, LogSink {}).map { it.label })
    }

    @Test
    fun `a rotation in flight cannot restore a signed-out login`(@TempDir tmp: Path): Unit = runBlocking {
        val files = OAuthAccountFiles()
        val primary = tmp.resolve("grok.json")
        val work = duringRefresh(primary) { assertTrue(files.remove(AuthKind.GrokOAuth, primary, "work")) }

        assertFalse(Files.exists(work))
        val found = files.discover(AuthKind.GrokOAuth, primary, LogSink {})
        assertEquals(listOf("primary"), found.map { it.label })
    }

    private suspend fun duringRefresh(primary: Path, edit: suspend () -> Unit): Path = coroutineScope {
        val signedIn = buildJsonObject {
            put(
                "tokens",
                buildJsonObject {
                    put("access_token", JsonPrimitive("access-before"))
                    put("refresh_token", JsonPrimitive("refresh-before"))
                },
            )
        }
        val work = OAuthAccountFiles().writeLabeled(AuthKind.GrokOAuth, primary, "work", signedIn)
        val posted = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val auth = GrokAuthProvider(
            authPath = work,
            authCacheMs = 0L,
            refreshCall = RefreshCall {
                posted.complete(Unit)
                answer.await()
                RefreshAttempt.Granted(GrokRefreshedTokens("access-rotated", "refresh-rotated"))
            },
            log = LogSink {},
        )

        val refresh = async { auth.refresh() }
        posted.await()
        val mutation = launch(start = CoroutineStart.UNDISPATCHED) { edit() }
        answer.complete(Unit)
        refresh.await()
        mutation.join()
        work
    }
}
