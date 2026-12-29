// The sign-in verbs against a daemon that answers late, badly or not at all, over real loopback HTTP. What the daemon
// may already be doing is never done a second time here, and a reply that says no is never read as a yes.
package splice.setup.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.auth.LoginAttempt
import splice.auth.OAuthLoginSpecs
import splice.auth.SignInResult
import splice.auth.claude.NativeAuthStart
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.DaemonConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.oauth.BrowserOpener
import splice.setup.DaemonUp
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths
import java.io.BufferedReader
import java.io.Reader
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SignInDaemonTest(@param:TempDir private val tmp: Path) {
    private val state = tmp.resolve("state")
    private val lines = mutableListOf<String>()
    private val output = TerminalOutput { lines += it }
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        start()
    }
    private val env = EnvReader { name ->
        when (name) {
            "HOME" -> tmp.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            "SPLICE_CONFIG" -> tmp.resolve("splice.toml").toString()
            "SPLICE_CONTROL_PORT" -> server.address.port.toString()
            else -> null
        }
    }

    init {
        MgmtKey(StatePaths(baseOverride = state)).get()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        workers.shutdownNow()
    }

    @Test
    fun `a sign-in whose start got no answer is followed in the daemon, not started again here`() {
        server.createContext("/api/auth/claude/login") { it.close() }
        val open = """{"logins":[{"head":"claude","id":"a1","state":"waiting"}]}"""
        server.createContext("/api/auth/logins", answering(open))
        server.createContext("/api/auth/claude/login/a1", answering("""{"state":"signed_in","label":"work"}"""))

        assertTrue(signInToClaude(), lines.toString())

        assertEquals("splice: signed in as work", lines.last())
    }

    @Test
    fun `a sign-in that may have started and can't be found is not started again here`() {
        server.createContext("/api/auth/claude/login") { it.close() }
        val open = """{"logins":[{"head":"other","id":"b1","state":"waiting"}]}"""
        server.createContext("/api/auth/logins", answering(open))

        assertFalse(signInToClaude(), lines.toString())

        assertTrue("may have started" in lines.last(), lines.toString())
    }

    @Test
    fun `a sign-in that ends in the browser does not wait for a code to be typed`() {
        val typing = AtomicBoolean()
        val gaveUp = AtomicBoolean()
        val endedWhileTyping = AtomicBoolean()
        val finished = CountDownLatch(1)
        val neverTypes = object : Reader() {
            override fun close() = Unit
            override fun read(into: CharArray, offset: Int, length: Int): Int {
                typing.set(true)
                if (!finished.await(5, TimeUnit.SECONDS)) gaveUp.set(true)
                return -1
            }
        }
        val asking = """"browser_url":"https://claude.com/cai/oauth/authorize?fixture=1","paste_code":true"""
        server.createContext("/api/auth/claude/login", answering("""{"id":"a1","state":"waiting",$asking}"""))
        server.createContext("/api/auth/claude/login/a1") { request ->
            val ends = typing.get()
            if (ends) endedWhileTyping.set(!gaveUp.get())
            val now = if (ends) "signed_in" else "waiting"
            answering("""{"id":"a1","state":"$now",$asking}""").handle(request)
        }

        try {
            assertTrue(signInToClaude(BufferedReader(neverTypes)), lines.toString())
        } finally {
            finished.countDown()
        }

        assertTrue(endedWhileTyping.get(), "the sign-in was only followed once the read had ended")
    }

    @Test
    fun `a sign-in stops at an answer too large to be the daemon's`() {
        server.createContext("/api/auth/claude/login", answering("""{"id":"a1","state":"waiting"}"""))
        val padding = "x".repeat(1_000_000)
        server.createContext("/api/auth/claude/login/a1", answering("""{"state":"signed_in","pad":"$padding"}"""))

        assertFalse(signInToClaude(), lines.toString())

        assertTrue("larger than" in lines.last(), lines.toString())
    }

    @Test
    fun `a command provider is signed in only where the daemon renewed its key`() {
        val held = """{"team":{"present":true,"verdict":{"state":"held"}}}"""
        val refresh = AtomicBoolean()
        server.createContext("/api/auth", answering(held))
        server.createContext("/api/auth/team/refresh") { request ->
            if (refresh.get()) {
                answering("""{"ok":false,"head":"team"}""").handle(request)
            } else {
                answering("""{"error":"the daemon is handing over"}""", status = 503).handle(request)
            }
        }

        val unavailable = assertInstanceOf(SignInResult.Failed::class.java, renewTeam())
        assertTrue("handing over" in unavailable.reason.orEmpty(), unavailable.reason)
        refresh.set(true)
        assertInstanceOf(SignInResult.Failed::class.java, renewTeam())
    }

    @Test
    fun `a command provider's key is renewed by the daemon its sign-in was told of`() = runBlocking {
        server.createContext("/api/auth", answering("""{"team":{"present":true}}"""))
        server.createContext("/api/auth/team/refresh", answering("""{"ok":true,"head":"team"}"""))
        val noSpecs = OAuthLoginSpecs { _, _, _, _, _ -> error("this provider signs in with a command") }
        val provider = ProviderConfig(Dialect.OPENAI_CHAT, "https://example.invalid", AuthConfig("command"))

        val result = TerminalSignIn(output, output, noSpecs, env).command(LoginAttempt("team", provider), "true")

        assertInstanceOf(SignInResult.SignedIn::class.java, result, lines.toString())
        assertEquals(listOf("Signed in to team"), lines)
    }

    @Test
    fun `a key rotation cut short is not reported as not done`() {
        server.createContext("/api/mgmt-key/rotate") { it.close() }

        assertEquals(1, RotateKeyCommand(env, output, output, DaemonUp { true }).run())

        assertFalse(lines.any { "was not replaced" in it }, lines.toString())
        assertTrue(lines.any { "may have been replaced" in it }, lines.toString())
    }

    private fun renewTeam(): SignInResult = runBlocking {
        CommandSignIn("team", "team", Dispatchers.IO, output)
            .inTerminal("true", env)
    }

    private fun signInToClaude(stdin: BufferedReader = BufferedReader(Reader.nullReader())): Boolean = runBlocking {
        val cli = ClaudeCliSignIn(
            output = output,
            browser = BrowserOpener { true },
            stdin = stdin,
            localSignIn = LocalClaudeSignIn(start = NativeAuthStart { error("a second sign-in was started here") }),
            installation = TopologyStatePaths(env, homeDir = tmp),
        )
        val daemon = DaemonConfig(stateDir = state.toString(), controlPort = server.address.port)
        cli.login("claude", Topology(daemon = daemon))
    }

    private fun answering(body: String, status: Int = 200) = HttpHandler { request: HttpExchange ->
        val bytes = body.toByteArray()
        request.sendResponseHeaders(status, bytes.size.toLong())
        request.responseBody.use { it.write(bytes) }
    }
}
