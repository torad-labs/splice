package splice.setup.auth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.claude.ClaudeAccountIdentity
import splice.auth.claude.ClaudeAccountFolders
import splice.auth.claude.ClaudeProfileCall
import splice.auth.claude.NativeAuthStart
import splice.auth.claude.NativeLoginTestProcess
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.DaemonConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.oauth.BrowserOpener
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyStatePaths
import splice.upstream.Ticker
import java.io.BufferedReader
import java.io.StringReader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

// why: synthetic far-future token expiry so local account landing treats the credential as live.
private const val TEST_TOKEN_EXPIRES_AT = 4_102_444_800_000L

class ClaudeCliSignInTest {
    private val noBrowser = BrowserOpener { true }
    private val immediateTicker = Ticker { true }

    private fun installation(home: Path, state: Path) = TopologyStatePaths(
        EnvReader { name -> state.toString().takeIf { name == "SPLICE_STATE_DIR" } },
        homeDir = home,
    )

    @Test
    fun `local fallback returns false when child exits 0 without persisting credentials`(@TempDir tmp: Path) =
        runBlocking {
            val state = tmp.resolve("state")
            val home = tmp.resolve("home")
            Files.createDirectories(home)
            val lines = mutableListOf<String>()
            val child = NativeLoginTestProcess("https://claude.com/cai/oauth/authorize?fixture=1\n").apply { finish(0) }
            val local = LocalClaudeSignIn(
                wrapOverride = WrapStateRead { ClaudeToRun.Wrapped("fixture-claude") },
                start = NativeAuthStart { child },
                profileCall = ClaudeProfileCall { null },
            )
            val cli = ClaudeCliSignIn(
                output = TerminalOutput { lines += it },
                browser = noBrowser,
                stdin = BufferedReader(StringReader("")),
                ticker = immediateTicker,
                client = offlineClient(),
                localSignIn = local,
                installation = installation(home, state),
            )

            val ok = cli.login("claude", Topology())

            assertFalse(ok, "exit 0 must never be returned when no credentials were persisted: $lines")
            assertTrue(ClaudeAccountFolders(state).accounts("claude").isEmpty())
            assertTrue(lines.any { "recorded no" in it }, lines.toString())
        }

    @Test
    fun `local fallback persists credentials to the real account store before returning true`(@TempDir tmp: Path) =
        runBlocking {
            val state = tmp.resolve("state")
            val home = tmp.resolve("home")
            Files.createDirectories(home)
            val lines = mutableListOf<String>()
            val child = NativeLoginTestProcess("https://claude.com/cai/oauth/authorize?fixture=1\n").apply { finish(0) }
            val local = LocalClaudeSignIn(
                wrapOverride = WrapStateRead { ClaudeToRun.Wrapped("fixture-claude") },
                start = NativeAuthStart { builder ->
                    val dir = Path.of(builder.environment().getValue("CLAUDE_CONFIG_DIR"))
                    Files.createDirectories(dir)
                    Files.writeString(
                        dir.resolve(".credentials.json"),
                        """{"claudeAiOauth":{"accessToken":"tok-local","refreshToken":"ref",""" +
                            """"expiresAt":$TEST_TOKEN_EXPIRES_AT}}""",
                    )
                    Files.writeString(
                        dir.resolve(".claude.json"),
                        """{"oauthAccount":{"accountUuid":"acct-uuid-1","emailAddress":"a@example.invalid"}}""",
                    )
                    child
                },
                profileCall = ClaudeProfileCall { ClaudeAccountIdentity("acct-uuid-1", "a@example.invalid") },
            )
            val cli = ClaudeCliSignIn(
                output = TerminalOutput { lines += it },
                browser = noBrowser,
                stdin = BufferedReader(StringReader("")),
                ticker = immediateTicker,
                client = offlineClient(),
                localSignIn = local,
                installation = installation(home, state),
            )

            val ok = cli.login("claude", Topology())

            assertTrue(ok, lines.toString())
            val stored = ClaudeAccountFolders(state).accounts("claude")
            assertEquals(listOf("account-2"), stored.map { it.label })
            assertEquals("tok-local", ClaudeAccountFolders(state).token("claude", "account-2"))
            assertTrue(lines.any { "signed in as account-2" in it }, lines.toString())
        }

    @Test
    fun `offline provider sign-in skips the native account and files another by label`(@TempDir tmp: Path) =
        runBlocking {
            val state = tmp.resolve("state")
            val home = tmp.resolve("home")
            val native = Files.createDirectories(home.resolve(".claude")).resolve(".credentials.json")
            val original = """{"claudeAiOauth":{"accessToken":"own","expiresAt":$TEST_TOKEN_EXPIRES_AT}}"""
            Files.writeString(native, original)
            val lines = mutableListOf<String>()
            val local = LocalClaudeSignIn(
                wrapOverride = WrapStateRead { ClaudeToRun.Wrapped("fixture-claude") },
                start = NativeAuthStart { builder ->
                    val dir = Path.of(builder.environment().getValue("CLAUDE_CONFIG_DIR"))
                    Files.createDirectories(dir)
                    Files.writeString(
                        dir.resolve(".credentials.json"),
                        """{"claudeAiOauth":{"accessToken":"tok-local","refreshToken":"ref",""" +
                            """"expiresAt":$TEST_TOKEN_EXPIRES_AT}}""",
                    )
                    Files.writeString(
                        dir.resolve(".claude.json"),
                        """{"oauthAccount":{"accountUuid":"acct-uuid-1","emailAddress":"a@example.invalid"}}""",
                    )
                    NativeLoginTestProcess("https://claude.com/cai/oauth/authorize?fixture=1\n").apply { finish(0) }
                },
                profileCall = ClaudeProfileCall { token ->
                    val id = if (token == "other") "acct-uuid-2" else "acct-uuid-1"
                    ClaudeAccountIdentity(id, "a@example.invalid")
                },
            )
            val cli = ClaudeCliSignIn(
                output = TerminalOutput { lines += it },
                browser = noBrowser,
                stdin = BufferedReader(StringReader("")),
                ticker = immediateTicker,
                client = offlineClient(),
                localSignIn = local,
                installation = installation(home, state),
            )

            val provider = ProviderConfig(
                Dialect.ANTHROPIC_PASSTHROUGH,
                "https://api.anthropic.com",
                AuthConfig("client"),
            )
            val declared = Topology(
                daemon = DaemonConfig(stateDir = tmp.resolve("selected").toString()),
                providers = mapOf("anthropic" to provider),
            )
            val selected = ClaudeAccountFolders(tmp.resolve("selected"))
            assertFalse(cli.login("anthropic", declared, label = "work"))
            assertTrue(lines.last().contains("already on this command as 'claude'"), lines.toString())
            assertTrue(selected.accounts("anthropic").isEmpty())
            assertEquals(original, Files.readString(native))

            Files.writeString(native, original.replace("own", "other"))
            val ok = cli.login("anthropic", declared, label = "work")

            assertTrue(ok, lines.toString())
            assertEquals(listOf("work"), selected.accounts("anthropic").map { it.label })
            assertEquals("tok-local", selected.token("anthropic", "work"))
            assertTrue(ClaudeAccountFolders(state).accounts("anthropic").isEmpty())
            assertTrue(lines.any { "signed in as work" in it }, lines.toString())
        }

    @Test
    fun `local fallback returns false when account profile verification fails`(@TempDir tmp: Path) = runBlocking {
        val state = tmp.resolve("state")
        val home = tmp.resolve("home")
        Files.createDirectories(home)
        val lines = mutableListOf<String>()
        val child = NativeLoginTestProcess("https://claude.com/cai/oauth/authorize?fixture=1\n").apply { finish(0) }
        val local = LocalClaudeSignIn(
            wrapOverride = WrapStateRead { ClaudeToRun.Wrapped("fixture-claude") },
            start = NativeAuthStart { builder ->
                val dir = Path.of(builder.environment().getValue("CLAUDE_CONFIG_DIR"))
                Files.createDirectories(dir)
                Files.writeString(
                    dir.resolve(".credentials.json"),
                    """{"claudeAiOauth":{"accessToken":"tok-bad","refreshToken":"ref",""" +
                        """"expiresAt":$TEST_TOKEN_EXPIRES_AT}}""",
                )
                Files.writeString(dir.resolve(".claude.json"), """{"oauthAccount":{"accountUuid":"acct-2"}}""")
                child
            },
            profileCall = ClaudeProfileCall { null },
        )
        val cli = ClaudeCliSignIn(
            output = TerminalOutput { lines += it },
            browser = noBrowser,
            stdin = BufferedReader(StringReader("")),
            ticker = immediateTicker,
            client = offlineClient(),
            localSignIn = local,
            installation = installation(home, state),
        )

        val ok = cli.login("claude", Topology())

        assertFalse(ok, "failed profile verification must not exit 0: $lines")
        assertTrue(ClaudeAccountFolders(state).accounts("claude").isEmpty())
    }

    @Test
    fun `daemon login sends the key beside the selected state, not the environment default`(@TempDir tmp: Path) =
        runBlocking {
            val state = tmp.resolve("selected")
            val defaults = tmp.resolve("other")
            val expected = MgmtKey(StatePaths(baseOverride = state)).get()
            MgmtKey(StatePaths(baseOverride = defaults)).get()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/api/auth/claude/login") { request ->
                val matched = request.requestHeaders.getFirst("Authorization") == "Bearer $expected"
                val status = if (matched) "signed_in" else "failed"
                val reply = """{"id":"login","state":"$status","label":"selected"}""".toByteArray()
                request.sendResponseHeaders(HttpStatus.OK, reply.size.toLong())
                request.responseBody.use { it.write(reply) }
            }
            server.start()
            try {
                val output = mutableListOf<String>()
                val local = LocalClaudeSignIn(start = NativeAuthStart { error("unexpected offline login") })
                val cli = ClaudeCliSignIn(
                    TerminalOutput { output += it },
                    localSignIn = local,
                    installation = installation(tmp, defaults),
                )
                val config = DaemonConfig(stateDir = state.toString(), controlPort = server.address.port)
                assertTrue(cli.login("claude", Topology(daemon = config)))
                assertEquals(listOf("splice: signed in as selected"), output)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `rejected paste-back surfaces refusal detail and retries without marking code sent`() = runBlocking {
        val lines = mutableListOf<String>()
        val postedCodes = mutableListOf<String>()
        var polls = 0
        val waitingStatus = buildJsonObject {
            put("id", "login-1")
            put("state", "waiting")
            put("browser_url", "https://claude.com/cai/oauth/authorize?fixture=paste")
            put("paste_code", true)
        }
        val signedInStatus = buildJsonObject {
            put("id", "login-1")
            put("state", "signed_in")
            put("label", "account-2")
        }
        val stubClient = object : ClaudeCliSignInClient {
            override fun mgmtKey(file: Path): String = "mgmt-key"

            override fun getJson(url: String, key: String): JsonObject {
                polls++
                return if (postedCodes.size >= 2) signedInStatus else waitingStatus
            }

            override fun postJson(url: String, key: String, body: String): JsonObject = waitingStatus

            override fun post(url: String, key: String, body: String): CliHttpResponse {
                val code = Json.parseToJsonElement(body).jsonObject.getValue("code").jsonPrimitive.content
                postedCodes += code
                return if (postedCodes.size == 1) {
                    CliHttpResponse(
                        HttpStatus.CONFLICT,
                        buildJsonObject { put("error", "native login is not accepting that code") },
                    )
                } else {
                    CliHttpResponse(HttpStatus.OK, waitingStatus)
                }
            }
        }
        val cli = ClaudeCliSignIn(
            output = TerminalOutput { lines += it },
            browser = noBrowser,
            stdin = BufferedReader(StringReader("bad-code\ngood-code\n")),
            ticker = immediateTicker,
            client = stubClient,
        )

        val ok = cli.login("claude", Topology())

        assertTrue(ok, lines.toString())
        assertEquals(listOf("bad-code", "good-code"), postedCodes)
        assertTrue(
            lines.any { "sign-in code rejected" in it && "native login is not accepting that code" in it },
            lines.toString(),
        )
        assertTrue(polls >= 2, "expected poll retry after rejected paste-back, got $polls")
    }

    @Test
    fun `a poll that gets no answer is asked again, and the sign-in still lands`() = runBlocking {
        val lines = mutableListOf<String>()
        val signedIn = buildJsonObject {
            put("id", "login-1")
            put("state", "signed_in")
            put("label", "work")
        }

        val ok = following(lines, null, null, signedIn).login("claude", Topology())

        assertTrue(ok, lines.toString())
        assertEquals("splice: signed in as work", lines.last())
        assertFalse(lines.any { "timed out" in it }, lines.toString())
    }

    /** The daemon answers no further than "restarting", so waiting for another state would never end. */
    @Test
    fun `a sign-in the daemon restarts to hold has landed`() = runBlocking {
        val lines = mutableListOf<String>()
        val restarting = buildJsonObject {
            put("id", "login-1")
            put("state", "restarting")
            put("label", "work")
        }

        assertTrue(following(lines, restarting).login("claude", Topology()), lines.toString())
        assertEquals("splice: signed in as work", lines.last())
    }

    @Test
    fun `a daemon that no longer holds the sign-in ends it with its own words`() = runBlocking {
        val lines = mutableListOf<String>()
        val unknown = buildJsonObject { put("error", "unknown login id") }

        assertFalse(following(lines, null, unknown).login("claude", Topology()), lines.toString())
        assertEquals("splice: unknown login id", lines.last())
    }

    /** A sign-in the daemon started, which then answers each poll with the next of [polls]; null is no answer. */
    private fun following(lines: MutableList<String>, vararg polls: JsonObject?): ClaudeCliSignIn {
        val answers = polls.iterator()
        val waiting = buildJsonObject {
            put("id", "login-1")
            put("state", "waiting")
            put("browser_url", "https://claude.com/cai/oauth/authorize?fixture=poll")
        }
        val daemon = object : ClaudeCliSignInClient {
            override fun mgmtKey(file: Path): String = "mgmt-key"
            override fun getJson(url: String, key: String): JsonObject? = answers.next()
            override fun postJson(url: String, key: String, body: String): JsonObject = waiting
            override fun post(url: String, key: String, body: String) = CliHttpResponse(HttpStatus.OK, waiting)
        }
        return ClaudeCliSignIn(
            output = TerminalOutput { lines += it },
            browser = noBrowser,
            stdin = BufferedReader(StringReader("")),
            ticker = immediateTicker,
            client = daemon,
        )
    }

    private fun offlineClient(): ClaudeCliSignInClient = object : ClaudeCliSignInClient {
        override fun mgmtKey(file: Path): String? = null
        override fun getJson(url: String, key: String): JsonObject? = null
        override fun postJson(url: String, key: String, body: String): JsonObject? = null
        override fun post(url: String, key: String, body: String): CliHttpResponse = CliHttpResponse(0, null, "offline")
    }
}
