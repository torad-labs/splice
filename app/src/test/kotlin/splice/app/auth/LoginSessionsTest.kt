package splice.app.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.signin.AccountMutation
import splice.accounts.signin.LoginFailure
import splice.accounts.signin.LoginStart
import splice.accounts.signin.LoginState
import splice.app.provider.ProviderLoginSpecs
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleAccountsTopology
import splice.auth.ConsoleLoginFlow
import splice.auth.LoginFlow
import splice.auth.LoginSessions
import splice.auth.SignInResult
import splice.auth.testing.loginStatus
import splice.core.config.UserHome
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.oauth.OAuthPrimaryAccount
import splice.oauth.codex.LoginCodex
import splice.upstream.LifecycleScope
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path

class LoginSessionsTest {
    private val consoleFlow = ConsoleLoginFlow(ProviderLoginSpecs())

    @Test
    fun `polling an unknown login id answers null, never throws`() {
        assertNull(LoginSessions(flow = consoleFlow).loginStatus("no-such-login-id"))
    }

    @Test
    fun `an api-key head refuses an added login by name`() = runTest {
        val accounts = accounts(AuthConfig("api-key"))
        assertEquals(LoginStart.UnsupportedAuthKind("api-key"), accounts.startLogin("team", null) { })
    }

    @Test
    fun `console reports a custom sign-in address and accepts a credential without restarting`() = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val auth = AuthConfig(
            "command",
            loginCommand = "echo https://example.invalid/sign-in",
            credentialCommand = "echo synthetic",
        )
        val accounts = accounts(auth, LoginSessions(scope, flow = consoleFlow))
        val login = accounts.startLogin("team", null) { error("command credentials are live") } as LoginStart.Started
        scope.coroutineContext.job.children.toList().joinAll()

        val result = requireNotNull(accounts.pollLogin(login.status.id))
        assertEquals(LoginState.SIGNED_IN, result.state)
        assertEquals("https://example.invalid/sign-in", result.prompt.browserUrl)
        assertNull(result.failure)
    }

    @Test
    fun `a failed command can be tried again while a missing command is a config error`() = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        for ((command, expected) in listOf("exit 7" to LoginFailure.NOT_COMPLETED, null to LoginFailure.CONFIG)) {
            val auth = AuthConfig("command", loginCommand = command, credentialCommand = "echo synthetic")
            val accounts = accounts(auth, LoginSessions(scope, flow = consoleFlow))
            val login = accounts.startLogin("team", null) { } as LoginStart.Started
            scope.coroutineContext.job.children.toList().joinAll()
            assertEquals(expected, accounts.pollLogin(login.status.id)?.failureKind)
        }
    }

    @Test
    fun `a failed login reports its exit without retaining the prompt or command output`() = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val log = StringBuilder()
        val auth = AuthConfig(
            "command",
            loginCommand = "echo https://example.invalid/private-address >&2; echo private-text >&2; exit 7",
            credentialCommand = "echo synthetic",
        )
        val accounts = accounts(auth, LoginSessions(scope, log = { log.append(it) }, flow = consoleFlow))
        val login = accounts.startLogin("team", null) { } as LoginStart.Started
        scope.coroutineContext.job.children.toList().joinAll()

        val result = requireNotNull(accounts.pollLogin(login.status.id))
        assertEquals("login_command exited 7", result.failureReason)
        assertNull(result.prompt.browserUrl)
        assertTrue("private-" !in log)
    }

    @Test
    fun `replacement and cancel close pending logins even before they announce a page`() = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val accounts = accounts(AuthConfig("custom-oauth"), LoginSessions(scope, flow = consoleFlow))
        val first = accounts.startLogin("team", "work") { } as LoginStart.Started
        val second = accounts.startLogin("team", "work") { } as LoginStart.Started

        assertEquals(LoginFailure.CANCELLED, accounts.cancelLogin(second.status.id)?.failureKind)
        assertEquals(LoginFailure.CANCELLED, accounts.pollLogin(first.status.id)?.failureKind)
        assertTrue(accounts.openLogins().isEmpty())
    }

    @Test
    fun `an explicit primary renewal cannot refile a removed first login`(@TempDir home: Path) = runTest {
        UserHome.within(home) {
            val file = home.resolve(".config/splice/auth/codex.json")
            Files.createDirectories(file.parent)
            Files.writeString(file, "{}")
            val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
            val finish = CompletableDeferred<Unit>()
            val sessions = LoginSessions(
                scope,
                flow = LoginFlow { _, _ ->
                    finish.await()
                    Files.writeString(file, """{"account":"replacement"}""")
                    SignInResult.SignedIn()
                },
            )
            val accounts = accounts(AuthConfig("chatgpt-oauth", file = file.toString()), sessions)
            val renewal = accounts.startLogin("team", "primary") { } as LoginStart.Started
            testScheduler.runCurrent()

            assertEquals(AccountMutation.Ok, accounts.removeAccount("team", "primary") { })
            finish.complete(Unit)
            scope.coroutineContext.job.children.toList().joinAll()
            assertEquals(LoginFailure.CANCELLED, accounts.pollLogin(renewal.status.id)?.failureKind)
            assertTrue(Files.notExists(file))
            val fresh = accounts.addLogin("team") { } as LoginStart.Started
            scope.coroutineContext.job.children.toList().joinAll()
            assertEquals(LoginState.LIVE_AFTER_RESTART, accounts.pollLogin(fresh.status.id)?.state)
            assertEquals("""{"account":"replacement"}""", Files.readString(file))
        }
    }

    @Test
    fun `a refused shared-file removal leaves its pending login and alias intact`(@TempDir home: Path) = runTest {
        val file = Files.writeString(home.resolve("shared.json"), "{}")
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val sessions = LoginSessions(scope, flow = LoginFlow { _, _ -> kotlinx.coroutines.awaitCancellation() })
        val accounts = accounts(AuthConfig("chatgpt-oauth", file = file.toString()), sessions)
        assertEquals(AccountMutation.Ok, accounts.nameAccount("team", "primary", "Work Team") { })
        val login = accounts.startLogin("team", null) { } as LoginStart.Started

        assertTrue(accounts.removeAccount("team", "primary") { } is AccountMutation.Refused)
        assertEquals(listOf(login.status.id), accounts.openLogins().map { it.id })
        assertEquals(LoginFailure.CANCELLED, accounts.cancelLogin(login.status.id)?.failureKind)
        assertEquals("{}", Files.readString(file))
        assertEquals("Work Team", OAuthPrimaryAccount().name(AuthKind.ChatgptOAuth, file))
    }

    @Test
    fun `a busy callback port tells the console which listener needs freeing`(@TempDir home: Path) = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val file = home.resolve("account.json")
        val port = LoginCodex().spec("team", file).callback.port
        val auth = AuthConfig("chatgpt-oauth", file = file.toString())
        val accounts = accounts(auth, LoginSessions(scope, flow = consoleFlow))
        ServerSocket().use { listener ->
            listener.bind(InetSocketAddress("127.0.0.1", port))
            val login = accounts.startLogin("team", null) { } as LoginStart.Started
            scope.coroutineContext.job.children.toList().joinAll()
            val status = requireNotNull(accounts.pollLogin(login.status.id))
            assertEquals(LoginState.FAILED, status.state)
            assertEquals(LoginFailure.NOT_COMPLETED, status.failureKind)
            assertNull(status.prompt.browserUrl)
            assertTrue("127.0.0.1:$port" in status.failureReason.orEmpty(), status.failureReason)
            assertTrue("another login" in status.failureReason.orEmpty(), status.failureReason)
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an invalid OAuth label fails as configuration before prompting`(@TempDir home: Path) = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val auth = AuthConfig("chatgpt-oauth", file = home.resolve("account.json").toString())
        val accounts = accounts(auth, LoginSessions(scope, flow = consoleFlow))
        val login = accounts.startLogin("team", "Bad Label") { } as LoginStart.Started
        scope.coroutineContext.job.children.toList().joinAll()

        val result = requireNotNull(accounts.pollLogin(login.status.id))
        assertEquals(LoginFailure.CONFIG, result.failureKind)
        assertTrue("invalid OAuth account label" in result.failureReason.orEmpty())
        assertNull(result.prompt.browserUrl)
    }

    @Test
    fun `future OAuth kinds remain eligible but cannot open a browser without a supported flow`() = runTest {
        val scope = LifecycleScope(StandardTestDispatcher(testScheduler))
        val accounts = accounts(AuthConfig("custom-oauth"), LoginSessions(scope, flow = consoleFlow))
        val login = accounts.startLogin("team", null) { } as LoginStart.Started
        scope.coroutineContext.job.children.toList().joinAll()
        val result = requireNotNull(accounts.pollLogin(login.status.id))
        assertNull(result.prompt.browserUrl)
        assertEquals(LoginFailure.NOT_COMPLETED, result.failureKind)
    }

    private fun accounts(
        auth: AuthConfig,
        sessions: LoginSessions = LoginSessions(flow = consoleFlow),
    ): ConsoleAccountsImpl {
        val provider = ProviderConfig(dialect = Dialect.OPENAI_CHAT, baseUrl = "https://example.invalid", auth = auth)
        val topology = Topology(
            heads = mapOf("team" to HeadConfig("login-test", 3099, "team--")),
            providers = mapOf("login-test" to provider),
        )
        return ConsoleAccountsImpl(sessions, topologies = ConsoleAccountsTopology { topology })
    }
}
