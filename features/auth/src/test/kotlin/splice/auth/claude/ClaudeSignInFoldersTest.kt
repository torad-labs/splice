// Which folders a Claude sign-in may read and write, driven through the console's own routes with a shell script in
// Claude Code's place. No real sign-in runs here and every credential is synthetic.
package splice.auth.claude

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.claude.ClaudeAccountIdentity
import splice.accounts.signin.ConsoleAccountsSource
import splice.accounts.signin.HeadRestart
import splice.accounts.signin.LoginFailure
import splice.accounts.signin.LoginRoutes
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleAccountsTopology
import splice.auth.LoginFlow
import splice.auth.LoginSessions
import splice.auth.SignInResult
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.auth.CredentialKey
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.CredentialLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger

private const val HEAD = "claude"
private const val EXPIRES = 4_000_000_000_000L
private const val POLL_MS = 20L

// Long enough for a sign-in that has looked for its account to reach the folder it files it in.
private const val REACHES_THE_FOLDER_MS = 300L

/** Claude Code's `auth login`, as the script `next` beside it says; it waits for the file `finish` before it ends. */
private const val CLAUDE = """#!/bin/sh
here="${'$'}(dirname "${'$'}0")"
mkdir -p "${'$'}CLAUDE_CONFIG_DIR"
printf 'https://claude.com/cai/oauth/authorize?fixture=allowed\n'
[ -f "${'$'}here/next" ] && . "${'$'}here/next"
while [ ! -f "${'$'}here/finish" ]; do sleep 0.02; done
exit 0
"""

class ClaudeSignInFoldersTest {
    @TempDir
    lateinit var tmp: Path

    private val state: Path get() = tmp.resolve("state")
    private val bin: Path get() = tmp.resolve("bin")
    private val scope = CoroutineScope(SupervisorJob() + ProcessDispatchers().io())
    private val looked = AtomicInteger()

    private val accounts by lazy {
        val auth = NativeClaudeAuth(
            WrapStateRead { ClaudeToRun.Wrapped(bin.resolve("claude").toString()) },
            emptyMap(),
            ProcessDispatchers().io(),
        )
        val held = ClaudeHeldLogins { _, _ -> null.also { looked.incrementAndGet() } }
        val folders = ClaudeAccountFolders(state, held = held)
        val provider = ProviderConfig(
            dialect = Dialect.ANTHROPIC_PASSTHROUGH,
            baseUrl = "https://example.invalid",
            auth = AuthConfig(CLIENT_AUTH_KIND),
        )
        val topology = Topology(
            heads = mapOf(HEAD to HeadConfig("anthropic", 3099, "claude--")),
            providers = mapOf("anthropic" to provider),
        )
        val generic = ConsoleAccountsImpl(
            LoginSessions(flow = LoginFlow { _, _ -> SignInResult.Failed(LoginFailure.NOT_COMPLETED) }),
            topologies = ConsoleAccountsTopology { topology },
        )
        val port = ClaudeAccountsPort(ClaudeAccountSignIn(folders, auth, scope), folders)
        ClaudeAccountsArm(generic) { port }
    }

    private val head = AccountHead(
        key = HEAD,
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(false, CLIENT_AUTH_KIND, emptyMap())
        },
        restart = HeadRestart {},
    )

    @BeforeEach
    fun install() {
        Files.createDirectories(bin)
        Files.writeString(bin.resolve("claude"), CLAUDE)
        Files.setPosixFilePermissions(bin.resolve("claude"), PosixFilePermissions.fromString("rwx------"))
    }

    @AfterEach
    fun stop() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }

    private fun ApplicationTestBuilder.routes() {
        val logins = LoginRoutes(AccountHeadResolver { _, _ -> head }, ConsoleAccountsSource { accounts })
        application {
            routing {
                post("/api/auth/{head}/login") { logins.startLogin(call) }
                get("/api/auth/{head}/login/{id}") { logins.pollLogin(call) }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.start(label: String): String {
        val body = client.post("/api/auth/$HEAD/login") { setBody("""{"label":"$label"}""") }.bodyAsText()
        return checkNotNull(field(json(body), "id")) { body }
    }

    /** The sign-in [id] once it has left [states]. */
    private suspend fun ApplicationTestBuilder.after(id: String, vararg states: String): JsonObject {
        while (true) {
            val status = json(client.get("/api/auth/$HEAD/login/$id").bodyAsText())
            if (field(status, "state") !in states) return status
            delay(POLL_MS)
        }
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun field(of: JsonObject, name: String): String? = of[name]?.jsonPrimitive?.contentOrNull

    private fun finish() = Files.writeString(bin.resolve("finish"), "")

    private fun credential(token: String) =
        """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"synthetic-refresh","expiresAt":$EXPIRES}}"""

    /** Files [token]'s profile as [account]'s, as Anthropic's answer would. */
    private fun proven(token: String, account: String) {
        val key = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")))
        ClaudeCredentialProfiles(state, {}).observed(key, ClaudeAccountIdentity(account, null))
    }

    /** What the next sign-ins write in the folder they are given: [token] and an account record. */
    private fun signsIn(token: String) = Files.writeString(
        bin.resolve("next"),
        """
        printf '%s' '${credential(token)}' > "${'$'}CLAUDE_CONFIG_DIR/.credentials.json"
        printf '%s' '{}' > "${'$'}CLAUDE_CONFIG_DIR/.claude.json"
        """.trimIndent() + "\n",
    )

    private fun account(label: String): Path = state.resolve("claude-accounts").resolve(HEAD).resolve(label)

    private fun labels(): List<String> = ClaudeAccountFolders(state).accounts(HEAD).map { it.label }

    @Test
    fun `a sign-in that wrote nothing never files what an earlier one could not clear`() = testApplication {
        routes()
        proven("synthetic-stale", "uuid-stale")
        val left = Files.createDirectories(state.resolve("claude-accounts-pending").resolve(HEAD).resolve("work"))
        Files.writeString(left.resolve(".credentials.json"), credential("synthetic-stale"))
        Files.writeString(left.resolve(".claude.json"), "{}")
        Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("r-x------"))
        try {
            finish()
            val ended = after(start("work"), "starting", "waiting")

            assertEquals(LoginFailure.NOT_COMPLETED.wire, field(ended, "failure_kind"), "$ended")
            assertEquals(emptyList<String>(), labels())
        } finally {
            Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `what a replaced sign-in still writes never lands as the newer one's account`() = testApplication {
        routes()
        proven("synthetic-late", "uuid-late")
        Files.writeString(bin.resolve("late.json"), credential("synthetic-late"))
        // A helper the first sign-in leaves behind, no longer its child, that writes once the second is waiting.
        Files.writeString(
            bin.resolve("next"),
            """
            if mkdir "${'$'}here/first" 2>/dev/null; then
              sh -c '(while [ ! -f "${'$'}1/go" ]; do sleep 0.02; done
                cp "${'$'}1/late.json" "${'$'}2/.credentials.json"; printf "{}" > "${'$'}2/.claude.json"
                : > "${'$'}1/wrote") >/dev/null 2>&1 &' helper "${'$'}here" "${'$'}CLAUDE_CONFIG_DIR"
              : > "${'$'}here/ready"
            fi
            """.trimIndent() + "\n",
        )
        val first = after(start("work"), "starting")
        assertEquals("waiting", field(first, "state"), "$first")
        while (!Files.exists(bin.resolve("ready"))) delay(POLL_MS)
        val second = start("work")
        assertEquals("waiting", field(after(second, "starting"), "state"))

        Files.writeString(bin.resolve("go"), "")
        while (!Files.exists(bin.resolve("wrote"))) delay(POLL_MS)
        finish()
        val ended = after(second, "waiting")

        assertEquals(LoginFailure.NOT_COMPLETED.wire, field(ended, "failure_kind"), "$ended")
        assertEquals(emptyList<String>(), labels())
    }

    @Test
    fun `one account signed in twice at once is filed once`() = testApplication {
        routes()
        signsIn("synthetic-same")
        proven("synthetic-same", "uuid-same")
        finish()
        val filing = CompletableDeferred<Unit>()

        val states = coroutineScope {
            // Both destinations are held, so each sign-in has looked for the account before either files it.
            val holding = listOf("account-2", "account-3").map { label ->
                val file = Files.createDirectories(account(label)).resolve(".credentials.json")
                async { CredentialLock.withLock(file) { filing.await() } }
            }
            val ids = listOf(start("account-2"), start("account-3"))
            while (looked.get() < ids.size) delay(POLL_MS)
            delay(REACHES_THE_FOLDER_MS)
            filing.complete(Unit)
            holding.forEach { it.await() }
            ids.map { field(after(it, "starting", "waiting"), "failure_kind") }
        }

        assertEquals(setOf(null, LoginFailure.ALREADY_ADDED.wire), states.toSet())
        val filed = ClaudeAccountFolders(state).accounts(HEAD).filter { it.identity?.uuid == "uuid-same" }
        assertEquals(1, filed.size, "$filed")
    }

    @Test
    fun `a label linked to another folder is no login of splice's, and a sign-in never writes through it`() =
        testApplication {
            routes()
            signsIn("synthetic-new")
            proven("synthetic-new", "uuid-work")
            proven("synthetic-foreign", "uuid-work")
            val foreign = Files.createDirectories(tmp.resolve("foreign"))
            Files.writeString(foreign.resolve(".credentials.json"), credential("synthetic-foreign"))
            Files.createDirectories(account("work").parent)
            Files.createSymbolicLink(account("work"), foreign)
            finish()

            assertEquals(emptyList<String>(), labels())
            val ended = after(start("work"), "starting", "waiting")

            assertEquals(LoginFailure.NOT_COMPLETED.wire, field(ended, "failure_kind"), "$ended")
            assertEquals(credential("synthetic-foreign"), Files.readString(foreign.resolve(".credentials.json")))
            assertEquals(1, Files.list(foreign).use { it.count() }, "nothing was added to it")
        }
}
