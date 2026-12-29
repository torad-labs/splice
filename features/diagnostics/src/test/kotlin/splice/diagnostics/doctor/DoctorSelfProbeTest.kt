// NEW: V4-230 — what doctor's daemon row says about a listener it probed, by what the probe found,
// and the daemon's own doctor, which reads the daemon's answers in process and probes nothing. The
// probe read refused, timed out and non-2xx alike as "nothing answering", so a daemon too busy to
// answer /health in 400ms read "stopped (starts on first launch)": in the console's own doctor, whose
// handler was that busy daemon, 3 page loads in 6 said so, and once raised a false WARN (2026-09-25).
package splice.diagnostics.doctor

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.COMMAND_STATE_HELD
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.daemonclient.DaemonHealth
import splice.diagnostics.doctor.accounts.JdkAccountPoolRead
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

private const val POOLED = """{"codex":{"account_pool":{"accounts":[{"label":"work"}],"selected_label":"work"}}}"""

/** A provider whose key a command supplies, and a state_dir no path can be made of. */
private val COMMAND_PROVIDER = """
    [daemon]
    state_dir = "bad\u0000dir"
    [providers.vault]
    dialect = "openai-chat"
    base_url = "https://vault.example/v1"
    auth = { kind = "command", credential_command = "true" }
    [[providers.vault.models]]
    id = "m"
    context_window = 8192
""".trimIndent()

class DoctorSelfProbeTest {

    @TempDir
    lateinit var tmp: Path

    private var daemon: HttpServer? = null

    /** Holds every /health answer until the test is done with the probe. */
    private val release = CountDownLatch(1)

    @AfterEach
    fun stop() {
        release.countDown()
        daemon?.stop(0)
    }

    /** A listener that accepts /health and answers only once [release] opens, which is after the
     *  probe's window has closed: a daemon too busy to answer in time. */
    private fun healthHeld(): Int {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { exchange ->
            release.await()
            val bytes = """{"version":"test","heads":0,"readyHeads":0,"failedHeads":0}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        daemon = server
        return server.address.port
    }

    private fun env(port: Int): EnvReader {
        val values = mapOf(
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
        )
        return EnvReader { values[it] }
    }

    private fun daemonRow(env: EnvReader): DoctorCheck =
        DoctorTestPorts.doctor().collect(env).sections.single { it.first == CHECK_DAEMON }.second.first()

    @Test
    fun `a daemon slow to answer health reads running and slow, with the time it waited`() {
        val port = healthHeld()
        val run = DoctorTestPorts.doctor().collect(env(port))
        val row = run.sections.toMap().getValue(CHECK_DAEMON).first()
        assertEquals(CheckStatus.WARN, row.status, row.detail)
        assertTrue(row.detail.startsWith("running on :$port, slow to answer"), row.detail)
        assertTrue(row.detail.contains("400ms"), row.detail)
        // The reads that would wait on it again say why they did not, never that the daemon is stopped.
        val accounts = run.sections.toMap().getValue("accounts").single()
        assertEquals("skipped (daemon slow to answer: /health waited 400ms)", accounts.detail)
    }

    @Test
    fun `the daemon's own doctor reads the answers it gave itself, never its own port`() {
        // Its port answers late, as a daemon busy serving this very request answered itself.
        val port = healthHeld()
        val asked = CopyOnWriteArrayList<String>()
        checkNotNull(daemon).createContext("/") { exchange ->
            asked += exchange.requestURI.path
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        MgmtKey(StatePaths(baseOverride = tmp.resolve("state"))).get()
        val version = DaemonHealth().cliVersion()
        val answers = DaemonAnswers(
            health = """{"version":"$version","heads":1,"readyHeads":1,"failedHeads":0}""",
            heads = """{"heads":[{"key":"codex","health":{"localOriginErrors":0,"providerErrors":0}}]}""",
            auth = POOLED,
            trace = emptyMap(), // this fixture exercises pool and health, not a booted trace
            unmappedTiers = mapOf("codex" to mapOf("opus" to "fixture/absent")),
            accounts = """{"accounts":[{"heads":["codex"],"label":"roster-login","selected":true,"available":true}]}""",
            claude = """{"providers":[{"provider":"vault","credential":{"state":"$COMMAND_STATE_HELD"}}]}""",
        )
        val reader = env(port)
        val config = tmp.resolve("config/splice/splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, COMMAND_PROVIDER)
        val run = DoctorTestPorts.doctor().collect(reader, answers = answers)
        val sections = run.sections.toMap()
        assertEquals(
            DoctorCheck(CHECK_DAEMON, CheckStatus.OK, "running $version on :$port"),
            sections.getValue(CHECK_DAEMON).first(),
        )
        assertEquals(
            CheckStatus.OK,
            sections.getValue("runtime").single { it.name == "provider codex errors" }.status,
            sections.getValue("runtime").toString(),
        )
        assertEquals(setOf("codex"), run.accountPools.keys)
        assertEquals(listOf("roster-login"), run.accountPools.getValue("codex").accounts.map { it.label })
        val missing = sections.getValue("configuration").single { it.name == "model-slot:codex:opus" }
        assertEquals(CheckStatus.WARN, missing.status)
        assertTrue(missing.detail.contains("fixture/absent"), missing.detail)
        val vault = sections.getValue("accounts").first { it.name == "provider:vault" }
        assertEquals(DoctorCheck("provider:vault", CheckStatus.OK, "vault: signed in"), vault)
        assertEquals(emptyList<String>(), asked, "the daemon asked itself over its own port")
    }

    /** RED before: the unreadable model list ended the whole report, and the sign-in was called missing. */
    @Test
    fun `what doctor could not read is said, and every other section still stands`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        MgmtKey(StatePaths(baseOverride = tmp.resolve("state"))).get()
        mapOf("/health" to """{"version":"test","heads":0}""", "/api/models" to "{}").forEach { (path, body) ->
            server.createContext(path) { exchange ->
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
        }
        server.start()
        daemon = server
        val config = tmp.resolve("config/splice/splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, COMMAND_PROVIDER)

        val live = DoctorTestPorts.doctor().collect(env(server.address.port)).sections.toMap()
        val models = live.getValue("configuration").single { "/api/models" in it.detail }
        assertEquals(CheckStatus.WARN, models.status, models.detail)
        val unread = live.getValue("accounts").single { it.name == "provider:vault" }
        assertEquals(CheckStatus.INFO, unread.status, unread.detail)
        assertTrue("/api/claude" in unread.detail, unread.detail)

        val stopped = DoctorTestPorts.doctor().collect(env(TestPorts.reserve())).sections.toMap()
        val unasked = stopped.getValue("accounts").single { it.name == "provider:vault" }
        assertEquals("vault: sign-in not read (daemon stopped)", unasked.detail)
        // The rows about this configuration name the folders this run reads, not the process's own.
        val fallback = stopped.getValue("configuration").single { "is not a usable path" in it.detail }
        assertTrue(tmp.resolve("state").toString() in fallback.detail, fallback.detail)
    }

    @Test
    fun `loopback tiers use the management key and preserve unresolved declarations`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val key = MgmtKey(StatePaths(baseOverride = tmp.resolve("state"))).get()
        server.createContext("/api/models") { exchange ->
            val authorized = exchange.requestHeaders.getFirst("Authorization") == "Bearer $key"
            val body = """{"heads":[{"head":"fixture","models":[""" +
                """{"id":"fixture/absent","slot":"opus","resolved":false},""" +
                """{"id":"fixture/live","slot":"sonnet","resolved":true},""" +
                """{"id":"fixture/other","slot":null,"resolved":false}]}]}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(if (authorized) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        daemon = server
        val reader = LoopbackDaemon(JdkAccountPoolRead())
        val environment = env(server.address.port)
        assertEquals(
            DaemonRead.Answered(mapOf("fixture" to mapOf("opus" to "fixture/absent"))),
            reader.unmappedTiers(server.address.port, environment),
        )
    }

    @Test
    fun `a port nothing listens on reads stopped`() {
        val row = daemonRow(env(TestPorts.reserve()))
        assertEquals(CheckStatus.INFO, row.status, row.detail)
        assertEquals("stopped (starts on first launch)", row.detail)
    }
}
