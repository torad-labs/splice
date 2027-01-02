// NEW: moved from app's AdminSupportTest with the code it tests (LAYOUT-01) — the control-port
// resolution and the two liveness probes now live here, and AdminSupport only delegates to them.
package splice.daemonclient

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.GATEWAY_VERSION
import splice.core.auth.CredentialVerdict
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DaemonClientTest {

    @Test
    fun `restart reads both bound ports when the daemon answers after the liveness window`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = CompletableFuture.delayedExecutor(750, TimeUnit.MILLISECONDS)
        server.createContext("/api/heads") { exchange ->
            val bytes = """{"heads":[{"port":3097},{"port":3098}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val ports = DaemonProbe.headPorts(server.address.port, "synthetic-key")
            assertEquals(Reading.Answered(listOf(3097, 3098)), ports)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `offline reads use the selected environment without creating a topology`(@TempDir tmp: Path) {
        val config = tmp.resolve("missing/splice.toml")
        val env = EnvReader {
            when (it) {
                "SPLICE_CONFIG" -> config.toString()
                "SPLICE_STATE_DIR" -> tmp.resolve("state").toString()
                "SPLICE_CONTROL_PORT" -> "47303"
                else -> null
            }
        }
        val settings = DaemonSettings(TerminalOutput { error(it) })
        assertEquals(47303, settings.controlPort(env))
        assertTrue(settings.supervisorUnit(env).isNotEmpty())
        assertFalse(Files.exists(config.parent))
    }

    @Test
    fun `rate turn counts stay unknown when either field is absent or invalid`() {
        fun rate(fields: String): splice.core.head.RateLimitHealth? = DaemonProbe.parseHeadsRuntime(
            """{"heads":[{"key":"synthetic","health":{$fields}}]}""",
        ).single().rateLimit
        assertEquals(null, rate(""))
        assertEquals(null, rate(""""provider_rate_limit_turns":4"""))
        assertEquals(null, rate(""""provider_rate_limit_turns":4,"cooldown_held_turns":-1"""))
        assertEquals(
            splice.core.head.RateLimitHealth(4, 6),
            rate(""""provider_rate_limit_turns":4,"cooldown_held_turns":6"""),
        )
    }

    @Test
    fun `controlPort diagnoses corrupt production topology before using defaults`(@TempDir tmp: Path) {
        val config = tmp.resolve("config/splice/splice.toml")
        Files.createDirectories(config.parent)
        Files.writeString(config, "[daemon\n")
        val env = EnvReader { name ->
            mapOf(
                "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
                "CLAUDEX_STATE_DIR" to tmp.resolve("state").toString(),
            )[name]
        }
        val errors = StringBuilder()

        DaemonSettings(TerminalOutput { errors.appendLine(it) }).controlPort(env)

        val diagnostic = errors.toString()
        assertTrue(diagnostic.contains("could not read $config"), diagnostic)
        assertTrue(diagnostic.contains("using default ports; a running daemon may appear stopped"), diagnostic)
    }

    // V4-109: the daemon honours [daemon].state_dir (DaemonProcess), so the CLI's key and port reads
    // must resolve the same dir; `splice restart` found no key when they did not. The environment
    // points at an EMPTY state dir, so a reader that ignores the topology finds nothing there, never
    // the operator's real key.
    @Test
    fun `the CLI reads the key and the state port where a declared state_dir put them`(@TempDir tmp: Path) {
        val declared = Files.createDirectories(tmp.resolve("declared"))
        Files.writeString(declared.resolve("mgmt-key"), "planted-key")
        Files.writeString(declared.resolve("config.json"), """{"controlPort": 47123}""")
        val config = tmp.resolve("splice.toml")
        Files.writeString(config, "[daemon]\nstate_dir = \"$declared\"\n")
        val env = EnvReader { name ->
            mapOf(
                "SPLICE_CONFIG" to config.toString(),
                "SPLICE_STATE_DIR" to Files.createDirectories(tmp.resolve("env-state")).toString(),
            )[name]
        }

        assertEquals(MgmtKeyRead.Present("planted-key"), MgmtKeyFile().read(env))
        assertEquals(47123, DaemonSettings(TerminalOutput {}).controlPort(env))
    }

    @Test
    fun `daemon probe requires the versioned splice HTTP health contract`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val body = AtomicReference("""{"ok":true,"version":"unrelated-service"}""")
        server.createContext("/health") { exchange ->
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            assertFalse(DaemonHealth().daemonUp(server.address.port))
            body.set("""{"ok":true,"version":"$GATEWAY_VERSION"}""")
            assertTrue(DaemonHealth().daemonUp(server.address.port))
        } finally {
            server.stop(0)
        }
    }

    // A list the CLI cannot read must never pass for a daemon that holds no head port: a restart would then report a
    // clean stop over a head that still holds its port.
    @Test
    fun `the head ports of a list that cannot be read are malformed, and an empty list is none`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val body = AtomicReference("")
        server.createContext("/api/heads") { exchange ->
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        fun ports(answer: String): Reading<List<Int>> {
            body.set(answer)
            return DaemonProbe.headPorts(server.address.port, "synthetic-key")
        }
        try {
            assertEquals(Reading.Answered(listOf(3097, 3098)), ports("""{"heads":[{"port":3097},{"port":3098}]}"""))
            assertEquals(Reading.Answered(emptyList<Int>()), ports("""{"heads":[]}"""))
            val unreadable = listOf("""{"heads":{}}""", "{}", """{"heads":[{"port":3097},{"key":"codex"}]}""")
            for (answer in unreadable) assertEquals(Reading.Malformed, ports(answer), answer)
        } finally {
            server.stop(0)
        }
    }

    // V4-293: a verdict this build cannot read (a newer word, a dated state with no date) read as Held,
    // "nothing to verify"; only a daemon that sent none predates verdicts.
    @Test
    fun `an unreadable verdict reads Unverified and an absent one Held`() {
        val seen = DaemonProbe.parseAuthSeen(
            """{"old":{"present":true},"undated":{"present":true,"verdict":{"state":"rejected"}},""" +
                """"newer":{"present":true,"verdict":{"state":"revoked","at_epoch_ms":5}},""" +
                """"dated":{"present":true,"verdict":{"state":"rejected","at_epoch_ms":5}}}""",
        )

        assertEquals(CredentialVerdict.Held, seen.getValue("old").verdict, "a daemon that sent no verdict")
        assertEquals(CredentialVerdict.Unverified, seen.getValue("undated").verdict, "a dated state with no date")
        assertEquals(CredentialVerdict.Unverified, seen.getValue("newer").verdict, "a word this build does not know")
        assertEquals(CredentialVerdict.Rejected(5), seen.getValue("dated").verdict)
    }

    // BS-4 DEFECT B: "/health stopped answering" is not proof the old daemon freed its control port,
    // so the cold-start gate reads the port itself. A bound-but-not-serving listener must read bound.
    @Test
    fun `controlPortBound reports a bound port as bound and a freed port as free`() {
        val port = TestPorts.reserve()
        ServerSocket(port).use { server ->
            assertTrue(DaemonHealth().controlPortBound(server.localPort), "an accepting listener is bound")
        }
        assertFalse(DaemonHealth().controlPortBound(port), "a closed port refuses — free")
    }
}
