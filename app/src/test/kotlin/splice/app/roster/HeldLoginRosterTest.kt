// NEW: 2026-12-15 — a Claude head's list asked with the Claude accounts added to it, through the daemon's own roster
// and probe, of a loopback Anthropic models endpoint that refuses a revoked token as Anthropic does. A token alive by
// its expiry can still be refused (revoked, or its account removed), and the head then sat on its kept list until that
// token expired while another account held one Anthropic accepts. A refused account now passes the list to the next,
// one signed in again is asked again at the next recheck, and when every one asked is refused the daemon log says how
// many that was.
package splice.app.roster

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.app.ModelsWiring
import splice.app.provider.ModelRosters
import splice.auth.EndpointModels
import splice.auth.claude.AddedLoginHeaders
import splice.auth.claude.ClaudeAccountMigration
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.storage.config.StatePaths
import splice.upstream.LifecycleScope
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

private const val HELD_HEAD = "claude"

/** 2100-01-01: a token that stays alive by its expiry through any run. */
private const val LIVE_UNTIL_MS = 4_102_444_800_000L

/** What Anthropic answers a token it does not accept. */
private const val REFUSAL = """{"type":"error","error":{"type":"authentication_error","message":"invalid token"}}"""

@Timeout(90)
class HeldLoginRosterTest {
    @Test
    fun `a provider probes its live list after losing its head without a new sign-in`(@TempDir tmp: Path) =
        runBlocking {
            val fixture = HeldLoginFixture(tmp, this)
            try {
                fixture.backend.serve("existing-login", "newly-listed-model")
                fixture.add("existing", "existing-login", addedAt = 1)
                assertEquals(listOf("newly-listed-model"), fixture.listAfterRemoval())
                val report = fixture.cli(tmp)
                assertTrue("newly-listed-model" in report, report)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun `splice models never lends a native login to a custom base or list URL`(@TempDir home: Path) {
        val state = home.resolve("state")
        val config = home.resolve("splice.toml")
        val values = mapOf(
            "HOME" to home.toString(),
            "SPLICE_CONFIG" to config.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
        )
        writeToken(home.resolve(".claude"), "native")
        AnthropicListBackend().use { backend ->
            backend.serve("native", "native-only")
            backend.serve("added", "provider-owned")
            for (key in listOf("claude", "anthropic")) {
                writeToken(state.resolve("claude-accounts/$key/work"), "added")
                for (base in listOf(backend.baseUrl, "https://api.anthropic.com")) {
                    Files.writeString(
                        config,
                        """
                        [providers.$key]
                        dialect = "anthropic-passthrough"
                        base_url = "$base"
                        models_url = "${backend.baseUrl}/v1/models"
                        auth = { kind = "client" }
                        """.trimIndent(),
                    )
                    val lines = mutableListOf<String>()
                    ModelsWiring.run(listOf(key, "--all"), EnvReader(values::get), TerminalOutput { lines.add(it) })
                    val report = lines.joinToString("\n")
                    assertTrue("provider-owned" in report && "native-only" !in report, report)
                }
            }
        }
    }

    private fun writeToken(dir: Path, token: String) {
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","expiresAt":$LIVE_UNTIL_MS}}""",
        )
    }

    @Test
    fun `a refused account passes the list to the next, and is asked again once it is signed in again`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val fixture = HeldLoginFixture(tmp, this)
        try {
            withTimeout(60.seconds) {
                fixture.backend.serve("live-second", "claude-second-model")
                fixture.backend.serve("signed-in-again-first", "claude-first-model")
                fixture.add("first", "revoked-first", addedAt = 1)
                fixture.add("second", "live-second", addedAt = 2)
                fixture.start()
                assertEquals(listOf("claude-second-model"), fixture.listed(), "the refused account passed it on")

                repeat(2) { fixture.credentialBeat.beat() }
                assertEquals(listOf("claude-second-model"), fixture.listed(), "the rechecks keep the list it lent")

                fixture.add("first", "signed-in-again-first", addedAt = 1)
                fixture.credentialBeat.beat()
                assertEquals(
                    listOf("claude-first-model"),
                    fixture.listed(),
                    "the first account, signed in again, is asked at the next recheck with no hourly refresh",
                )
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `when every account asked is refused, the line says how many it asked and how one is renewed`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val fixture = HeldLoginFixture(tmp, this)
        try {
            withTimeout(60.seconds) {
                fixture.add("first", "revoked-first", addedAt = 1)
                fixture.add("second", "revoked-second", addedAt = 2)
                fixture.add("third", "expired-third", addedAt = 3, expiresAt = 1)
                fixture.start()
                val line = fixture.daemonLog.single { it.startsWith("[$HELD_HEAD] models: ") }
                val asked = "refused the 2 Claude accounts added to splice for '$HELD_HEAD' that it was asked with"
                assertTrue(asked in line, line)
                assertTrue("(HTTP 401)" in line, line)
                assertTrue("needs signing in again on splice's accounts page" in line, line)
            }
        } finally {
            fixture.close()
        }
    }
}

/** A Claude head on a loopback Anthropic models endpoint, with its accounts filed in the daemon's state folder as a
 *  sign-in on splice's accounts page files them, and both roster beats held by the test. */
private class HeldLoginFixture(tmp: Path, parent: CoroutineScope) {
    private val scope = LifecycleScope(parent.coroutineContext)
    private val paths = StatePaths(baseOverride = tmp.resolve("state"))
    val backend = AnthropicListBackend()

    /** Every line the daemon would write to its log, in order. */
    val daemonLog = CopyOnWriteArrayList<String>()
    private val log = LogSink { daemonLog += it }
    private val hourly = HeldBeat()
    val credentialBeat = HeldBeat()

    private val heads = mapOf(
        HELD_HEAD to
            ProviderConfig(Dialect.ANTHROPIC_PASSTHROUGH, backend.baseUrl, AuthConfig("client"), local = false),
    )
    private val rosters = ModelRosters(
        paths,
        log,
        EndpointModels(EnvReader { null }, log, added = AddedLoginHeaders(paths.stateDir)),
        ticker = hourly,
        credentialTicker = credentialBeat,
    )

    /** Files [label]'s sign-in, or replaces it, as Claude Code writes the credential file in its folder. */
    fun add(label: String, token: String, addedAt: Long, expiresAt: Long = LIVE_UNTIL_MS) {
        val folder = paths.stateDir.resolve("claude-accounts").resolve(HELD_HEAD).resolve(label)
        Files.createDirectories(folder)
        Files.writeString(
            folder.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"r-$label","expiresAt":$expiresAt}}""",
        )
        Files.writeString(folder.resolve(".splice-account.json"), """{"added_at":$addedAt}""")
    }

    fun cli(tmp: Path): String {
        val config = tmp.resolve("splice.toml")
        Files.writeString(
            config,
            """
            [providers.my-provider]
            dialect = "anthropic-passthrough"
            base_url = "${backend.baseUrl}"
            auth = { kind = "client" }
            local = false
            """.trimIndent(),
        )
        val values = mapOf("SPLICE_CONFIG" to config.toString(), "SPLICE_STATE_DIR" to paths.stateDir.toString())
        val lines = mutableListOf<String>()
        ModelsWiring.run(listOf("my-provider", "--all"), EnvReader(values::get), TerminalOutput { lines.add(it) })
        return lines.joinToString("\n")
    }

    suspend fun listAfterRemoval(): List<String> {
        val provider = "my-provider"
        val after = Topology(providers = mapOf(provider to heads.getValue(HELD_HEAD)))
        val boot = ClaudeAccountMigration(paths.stateDir, log)
        boot.beforeDiscovery(after.copy(heads = mapOf(HELD_HEAD to HeadConfig(provider, 3099, "test"))))
        boot.beforeDiscovery(after)
        rosters.resolve(after.providers)
        return rosters.forHead(provider).map { it.id }
    }

    /** What the daemon does at its start: ask every head's list, then start both roster loops. */
    suspend fun start() {
        rosters.resolve(heads)
        rosters.start(scope, heads)
        hourly.waiting()
        credentialBeat.waiting()
    }

    /** The ids of the models the head's list holds now. */
    fun listed(): List<String> = rosters.forHead(HELD_HEAD).map { it.id }

    suspend fun close() {
        scope.coroutineContext.job.cancelAndJoin()
        backend.close()
    }
}

/** A loopback Anthropic models endpoint: the list it answers each token it serves, and a 401 to any other. */
private class AnthropicListBackend : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val lists = ConcurrentHashMap<String, String>()

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/v1/models") { exchange ->
            val listed = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.let(lists::get)
            val bytes = (listed ?: REFUSAL).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            val status = if (listed == null) HttpStatus.UNAUTHORIZED else HttpStatus.OK
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    /** What GET /v1/models answers a request signed with [token]: [model] alone, in Anthropic's own shape. */
    fun serve(token: String, model: String) {
        lists[token] = """{"data":[{"type":"model","id":"$model","display_name":"$model",""" +
            """"max_input_tokens":200000}],"has_more":false}"""
    }

    override fun close() {
        server.stop(0)
    }
}
