// Removing and renaming an added login through the console's own routes, while something else works on the same files.
package splice.auth

import io.ktor.client.request.delete
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.delete
import io.ktor.server.routing.patch
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.AccountEditRoutes
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.signin.HeadRestart
import splice.accounts.signin.LoginFailure
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.oauth.OAuthAccountFiles
import splice.upstream.credentials.CredentialLock
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

// Longer than a refresh waits for the lock before it runs without it, with room for its last poll.
private const val PAST_REFRESH_WAIT_MS = CredentialLock.CREDENTIAL_LOCK_WAIT_MS + 3_000L

// Long enough for two requests to look at the label and reach the lock.
private const val BOTH_ASKED_MS = 1_000L

private const val SPLIT_ATTEMPTS = 200

class OAuthAccountEditRoutesTest {
    @TempDir
    lateinit var dir: Path

    private val kind = AuthKind.GrokOAuth
    private val primary: Path get() = dir.resolve("grok.json")
    private val pool: Path get() = OAuthAccountFiles().poolDir(kind, primary)

    private val head = AccountHead(
        key = "team",
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(true, "grok-oauth")
        },
        restart = HeadRestart {},
    )

    private fun ApplicationTestBuilder.routes() {
        val auth = AuthConfig(kind.wire, file = primary.toString())
        val provider = ProviderConfig(dialect = Dialect.OPENAI_CHAT, baseUrl = "https://example.invalid", auth = auth)
        val topology = Topology(
            heads = mapOf("team" to HeadConfig("team", 3099, "team--")),
            providers = mapOf("team" to provider),
        )
        val flow = LoginFlow { _, _ -> SignInResult.Failed(LoginFailure.NOT_COMPLETED) }
        val accounts = ConsoleAccountsImpl(
            LoginSessions(flow = flow),
            topologies = ConsoleAccountsTopology { topology },
        )
        val edits = AccountEditRoutes(AccountHeadResolver { _, _ -> head }, { accounts })
        routing {
            delete("/api/auth/{head}/accounts/{label}") { edits.removeAccount(call) }
            patch("/api/auth/{head}/accounts/{label}") { edits.relabelAccount(call) }
        }
    }

    private suspend fun ApplicationTestBuilder.remove(label: String): HttpResponse =
        client.delete("/api/auth/team/accounts/$label")

    private suspend fun ApplicationTestBuilder.relabel(label: String, newLabel: String): HttpResponse =
        client.patch("/api/auth/team/accounts/$label") { setBody("""{"label":"$newLabel"}""") }

    private fun signIn(label: String): Path {
        val tokens = buildJsonObject { put("refresh_token", JsonPrimitive("$label-before")) }
        return OAuthAccountFiles().writeLabeled(kind, primary, label, tokens)
    }

    @Test
    fun `an edit waits for a renewal in another process, however long it takes`() = testApplication {
        val gone = signIn("gone")
        val work = signIn("work")
        routes()
        RenewalElsewhere(gone, work).use { renewal ->
            // Real time: the refresh's own wait for the lock is what this outlasts.
            withContext(Dispatchers.IO) {
                val edits = listOf(async { remove("gone") }, async { relabel("work", "job") })
                assertNull(
                    withTimeoutOrNull(PAST_REFRESH_WAIT_MS) { edits.awaitAll() },
                    "the edits must not run while the renewal still holds both logins",
                )
                renewal.finish()
                assertEquals(listOf(HttpStatusCode.OK, HttpStatusCode.OK), edits.awaitAll().map { it.status })
            }
        }

        assertFalse(Files.exists(gone), "the renewal must not bring the removed login back")
        assertFalse(Files.exists(work), "the renewal must not bring the old label back")
        val renamed = Files.readString(pool.resolve("job.json"))
        assertTrue("work-rotated" in renamed, "the renamed login holds the renewed token: $renamed")
    }

    @Test
    fun `two logins renamed to one free label at the same moment both survive`() = testApplication {
        val first = signIn("first")
        val second = signIn("second")
        routes()
        RenewalElsewhere(first, second).use { renewal ->
            withContext(Dispatchers.IO) {
                val edits = listOf(async { relabel("first", "job") }, async { relabel("second", "job") })
                assertNull(withTimeoutOrNull(BOTH_ASKED_MS) { edits.awaitAll() }, "both renames wait for the renewal")
                renewal.finish()
                val answers = edits.awaitAll().map { it.status }.toSet()
                assertEquals(setOf(HttpStatusCode.OK, HttpStatusCode.BadRequest), answers)
            }
        }

        val tokens = Files.list(pool).use { files ->
            files.filter { it.toString().endsWith(".json") }.map { Files.readString(it) }.toList()
        }
        assertEquals(2, tokens.size, "one login took the label and the other kept its own")
        assertTrue(tokens.any { "first-rotated" in it }, "the first login is still there")
        assertTrue(tokens.any { "second-rotated" in it }, "the second login is still there")
    }

    /** The window is the few file operations between the new credential landing and the name moving, so the rename runs
     *  until the other writer has hit it many times over. */
    @Test
    fun `a name taken in the middle of a rename never leaves a login split across two labels`() = testApplication {
        routes()
        repeat(SPLIT_ATTEMPTS) { attempt ->
            val credential = signIn("work-$attempt")
            Files.writeString(pool.resolve("work-$attempt-quota.json"), "{}")
            Files.writeString(pool.resolve("work-$attempt.name"), "Work Team")
            withContext(Dispatchers.IO) {
                val taker = async { nameOnceSignedIn("job-$attempt") }
                val renamed = relabel("work-$attempt", "job-$attempt").status == HttpStatusCode.OK
                taker.cancelAndJoin()

                val label = if (renamed) "job-$attempt" else "work-$attempt"
                val left = if (renamed) "work-$attempt" else "job-$attempt"
                assertEquals("Work Team", Files.readString(pool.resolve("$label.name")), "renamed: $renamed")
                assertTrue(Files.exists(pool.resolve("$label.json")), "renamed: $renamed")
                assertTrue(Files.exists(pool.resolve("$label-quota.json")), "renamed: $renamed")
                assertFalse(Files.exists(pool.resolve("$left.json")), "renamed: $renamed")
                assertFalse(Files.exists(pool.resolve("$left-quota.json")), "renamed: $renamed")
                assertEquals(renamed, !Files.exists(credential))
            }
        }
    }

    /** Names [label] the moment its credential is there, as a rename of its display name would. */
    private suspend fun nameOnceSignedIn(label: String) {
        val credential = pool.resolve("$label.json")
        while (!Files.exists(credential)) yield()
        try {
            Files.writeString(pool.resolve("$label.name"), "Somebody Else", StandardOpenOption.CREATE_NEW)
        } catch (late: FileAlreadyExistsException) {
            // The rename moved its own name there first.
            assertEquals("$label.name", Path.of(late.file).fileName.toString())
        }
    }
}

/** Another process that read [credentials] under their locks and is still waiting for its token endpoint. */
private class RenewalElsewhere(vararg credentials: Path) : AutoCloseable {
    private val process = ProcessBuilder(
        listOf(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp",
            System.getProperty("java.class.path"),
            RenewingProcess::class.java.name,
        ) + credentials.map { it.toString() },
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    init {
        assertEquals("posted", process.inputStream.bufferedReader().readLine())
    }

    /** The endpoint answers: the process writes the rotated tokens and releases the locks. */
    fun finish() {
        process.outputStream.close()
        assertEquals(0, process.waitFor())
    }

    override fun close() {
        process.destroyForcibly()
    }
}

internal object RenewingProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val read = args.map { Path.of(it) }.associateWith { Files.readString(it) }
        val locks = read.keys.map { path ->
            val file = path.resolveSibling("${path.fileName}.lock")
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).also { it.lock() }
        }
        println("posted")
        System.`in`.read()
        read.forEach { (path, before) -> Files.writeString(path, before.replace("-before", "-rotated")) }
        locks.forEach { it.close() }
    }
}
