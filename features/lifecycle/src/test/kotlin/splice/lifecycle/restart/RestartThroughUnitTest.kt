// NEW: V4-243 — `splice restart` restarts the unit's own daemon THROUGH the unit. RED on the pre-fix
// verb: it POSTed the daemon's shutdown, and once the ports were free it ran `systemctl start` on a
// unit still active in its shutdown tail, a no-op; the daemon's exit then waited out the unit's
// restart backoff (46 s at the sixth automatic restart, 2026-09-25 18:15:32 to 18:16:18 CDT).
// Driven through the verb against a loopback daemon and a systemctl that records every call and
// plays systemd's part: `restart` brings up the new version, `start` serves it again after a stop.
package splice.lifecycle.restart

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.topology.ServerAddress
import splice.core.util.EnvReader
import splice.daemonclient.DaemonSettings
import splice.lifecycle.start.DaemonColdStart
import splice.lifecycle.start.SupervisedStart
import splice.lifecycle.start.Systemctl
import splice.lifecycle.start.SystemdUnitDaemon
import splice.lifecycle.start.UnitActiveState
import splice.lifecycle.units.ListenerSocketTarget
import splice.lifecycle.units.RestartSockets
import splice.storage.config.RunningJar
import java.net.InetSocketAddress
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val UNIT = "splice-test.service"
private const val OLD = "old-version"
private const val NEW = "new-version"
private const val SHORT_STARTUP_POLLS = 8
private const val LEGACY_STATE = ".claude-codex/state"
private const val NO_HEADS = "[]"
private const val COMPACTING_HEAD =
    """[{"key":"claudex","hands_over":true,"gate":{"inflight":1,"live":[{"compact":true,"age_ms":1000}]}}]"""

/** `systemctl is-active` for a unit that is not running. */
private const val INACTIVE = 3

internal open class UnitRestartRig {

    /** A daemon that answers /health with [version], lists no heads, and stops listening when its
     *  shutdown route is called, as a stopping daemon frees its port. [serveAgain] is the new
     *  process a unit start brings up on the same port. [process] is what /health says of the process serving: its
     *  pid, and whether its launcher can start the next daemon beside it (#523). */
    protected class FakeDaemon(@Volatile var version: String) {
        private var server: HttpServer = serve(0)
        val port: Int = server.address.port
        val shutdowns = AtomicInteger()

        @Volatile
        var process: String = ""

        @Volatile var onHealth: () -> Unit = {}

        @Volatile var onHeads: () -> Unit = {}

        /** The heads /api/heads lists. */
        @Volatile var heads: String = NO_HEADS

        @Volatile var onShutdown: (() -> Unit)? = null

        @Volatile var replacedAtPost = false

        /** What a listener of another installation answers the shutdown POST: the key it was sent is not its own. */
        @Volatile var shutdownStatus: Int? = null

        private fun serve(on: Int): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", on), 0).apply {
            createContext("/health") { ex ->
                val body = """{"ok":true,"version":"$version"$process}"""
                onHealth()
                ex.reply(body)
            }
            createContext("/api/heads") { ex ->
                onHeads()
                ex.reply("""{"heads":$heads}""")
            }
            createContext("/api/daemon/shutdown") { ex ->
                val declined = shutdownStatus
                if (declined != null) {
                    ex.sendResponseHeaders(declined, -1)
                    ex.close()
                    return@createContext
                }
                val conflict = replacedAtPost && ex.requestURI.query == "standalone=101"
                if (!conflict) shutdowns.incrementAndGet()
                val replacement = onShutdown
                replacement?.invoke()
                ex.sendResponseHeaders(if (conflict) 409 else 202, -1)
                ex.close()
                if (replacement == null) Thread { stop(0) }.start()
            }
            start()
        }

        fun serveAgain(newVersion: String) {
            version = newVersion
            server = serve(port)
        }

        fun close() = server.stop(0)

        private fun HttpExchange.reply(body: String) {
            val bytes = body.toByteArray()
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(200, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }
    }

    /** `cat` finds the unit; `is-active` answers [active]; `restart` and `start` play systemd, and `kill` is the
     *  signal that asks the unit's launcher for the next daemon. */
    protected class FakeSystemctl(
        private val active: Boolean,
        private val restartOk: Boolean = true,
        private val onRestart: () -> Unit = {},
        private val onStart: () -> Unit = {},
        private val onSignal: () -> Unit = {},
        val environment: String? = null,
    ) : Systemctl {
        val calls = CopyOnWriteArrayList<List<String>>()
        override fun invoke(args: List<String>): Int {
            calls += args
            return when (args[0]) {
                "cat" -> 0
                "is-active" -> isActive()
                "restart" -> restart()
                "start" -> 0.also { onStart() }
                "kill" -> 0.also { onSignal() }
                else -> error("unexpected systemctl verb: $args")
            }
        }

        private fun isActive(): Int = if (active) 0 else INACTIVE

        private fun restart(): Int = if (restartOk) 0.also { onRestart() } else 1
    }

    protected val lines = CopyOnWriteArrayList<String>()

    /** The verb, reading its port from a temp config and its mgmt key from a temp state dir, with a
     *  cold start whose systemctl is [ctl] and whose unit is [UNIT]: no host config, no real unit. [state] is what
     *  systemd says the unit is doing; with none, the unit is asked by exit code alone, as [ctl] answers
     *  `is-active`. */
    protected fun command(
        tmp: Path,
        port: Int,
        ctl: FakeSystemctl,
        selectors: Map<String, String> = emptyMap(),
        state: UnitActiveState? = null,
    ): RestartCommand {
        val stateDir = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        Files.writeString(stateDir.resolve("mgmt-key"), "test-mgmt-key")
        val config = Files.createDirectories(tmp.resolve(".config/splice")).resolve("splice.toml")
        Files.writeString(config, "[daemon]\ncontrol_port = $port\n")
        val env = EnvReader { name -> if (name == "HOME") tmp.toString() else selectors[name] }
        val out = TerminalOutput { lines += it }
        val settings = DaemonSettings(out)
        val supervised = SupervisedStart(
            ctl,
            env,
            settings,
            unitName = { UNIT },
            unitDaemon = SystemdUnitDaemon { ctl.environment ?: "HOME=$tmp\n" },
            unitState = state,
        )
        val coldStart = DaemonColdStart(out, out, env, RunningJar { null }, supervised, SHORT_STARTUP_POLLS)
        return RestartCommand(out, out, env, RunningJar { null }, coldStart)
    }
}

internal class EnsureLaunchTest : UnitRestartRig() {
    @Test
    fun `a handover can recover after a bad edit only with this installation's lock`(@TempDir tmp: Path) {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val daemon = FakeDaemon(GATEWAY_VERSION)
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            val state = tmp.resolve(LEGACY_STATE)
            val pid = ProcessHandle.current().pid()
            daemon.process = ""","pid":$pid"""
            Files.writeString(state.resolve("launch-target"), "${pid + 1} ${daemon.port} digest -\n")
            Files.writeString(tmp.resolve(".config/splice/splice.toml"), "broken = \"unclosed")
            val lock = Files.createFile(state.resolve("daemon.lock"))
            FileChannel.open(lock, StandardOpenOption.WRITE).use { channel ->
                assertEquals(null, verb.ensureLaunch(), lines.toString())
                channel.lock().use {
                    assertEquals(daemon.port, verb.ensureLaunch()?.controlPort, lines.toString())
                }
                assertEquals(null, verb.ensureLaunch(), lines.toString())
            }
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a broken edit can use this running version but never replaces another one`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(GATEWAY_VERSION)
        val ctl = FakeSystemctl(active = false)
        val env = mapOf("SPLICE_CONTROL_PORT" to daemon.port.toString())
        try {
            val verb = command(tmp, daemon.port, ctl, env)
            Files.writeString(tmp.resolve(".config/splice/splice.toml"), "broken = \"unclosed")
            assertEquals(daemon.port, verb.ensureLaunch()?.controlPort, lines.toString())
            assertTrue(lines.any { "already loaded" in it && "check-config --fix" in it })
            daemon.version = OLD
            assertEquals(null, verb.ensureLaunch())
            assertEquals(0, daemon.shutdowns.get())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `the last launch tells where to find the running version after a bad edit`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(GATEWAY_VERSION)
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            Files.writeString(tmp.resolve(LEGACY_STATE).resolve("launch-target"), "101 ${daemon.port} digest -\n")
            Files.writeString(tmp.resolve(".config/splice/splice.toml"), "broken = \"unclosed")
            assertEquals(null, verb.ensureLaunch(), "a version alone cannot identify the remembered daemon")
            daemon.process = ""","pid":202"""
            assertEquals(null, verb.ensureLaunch(), "another installation has taken the remembered port")
            assertTrue(lines.any { "Cannot verify the listener" in it && "check-config --fix" in it })
            assertEquals(0, daemon.shutdowns.get())
            daemon.process = ""","pid":101"""
            assertEquals(daemon.port, verb.ensureLaunch()?.controlPort, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a stale wrapper launch rolls the matching legacy unit through its symlink`(@TempDir tmp: Path) {
        val root = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        val alias = Files.createSymbolicLink(tmp.resolve("alias"), root)
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(
            active = true,
            restartOk = false,
            onSignal = {
                daemon.process = ""","pid":202,"launcher":"$SHIM_VERSION""""
                daemon.version = GATEWAY_VERSION
            },
        )
        try {
            val verb = command(tmp, daemon.port, ctl, mapOf("SPLICE_STATE_DIR" to alias.toString()))
            val launch = verb.ensureLaunch()
            assertEquals(daemon.port, launch?.controlPort, lines.toString())
            assertEquals(alias, launch?.stateDir)
            assertEquals(0, daemon.shutdowns.get())
            assertEquals(GATEWAY_VERSION, daemon.version)
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a matching version cannot authorize a launch against another state or another home's unit port`(
        @TempDir tmp: Path,
    ) {
        val daemon = FakeDaemon(GATEWAY_VERSION)
        val other = Files.createDirectory(tmp.resolve("other"))
        Files.writeString(other.resolve("mgmt-key"), "other-key")
        val samePort = "SPLICE_CONTROL_PORT" to daemon.port.toString()
        val otherHome = "HOME=$other\nSPLICE_CONTROL_PORT=${daemon.port}\n"
        try {
            val arms = listOf(
                ("SPLICE_STATE_DIR" to other.toString()) to FakeSystemctl(active = true),
                samePort to FakeSystemctl(active = true, environment = otherHome),
            )
            for ((selector, ctl) in arms) {
                val verb = command(tmp, daemon.port, ctl, mapOf(selector))
                assertEquals(null, verb.ensureLaunch(), "$selector: $lines")
                val config = tmp.resolve(".config/splice/splice.toml")
                val original = Files.readString(config)
                Files.writeString(config, "broken = \"unclosed")
                assertEquals(null, verb.ensureLaunch(), "broken file, $selector: $lines")
                Files.writeString(config, original)
                daemon.version = OLD
                assertEquals(RestartResult.FAILED, verb.restart(NEW, waitForCompactions = false))
                assertEquals(0, daemon.shutdowns.get(), "$selector: $lines")
                daemon.version = GATEWAY_VERSION
            }
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a stale wrapper launch leaves a replacement unit generation alone`(@TempDir tmp: Path) {
        for (replacement in listOf(OLD, GATEWAY_VERSION)) {
            val daemon = FakeDaemon(OLD).apply {
                process = ""","pid":101"""
                onHealth = {
                    onHealth = {}
                    process = ""","pid":202"""
                    version = replacement
                }
            }
            val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
            try {
                val launch = command(tmp, daemon.port, ctl).ensureLaunch()
                assertEquals(replacement, daemon.version, lines.toString())
                assertEquals(replacement == GATEWAY_VERSION, launch != null, lines.toString())
                assertEquals(0, daemon.shutdowns.get())
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `wrapper stale decision cannot transfer to another standalone generation`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            onHealth = { process = ""","pid":202""" }
        }
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            assertEquals(null, verb.ensureLaunch())
            assertEquals(0, daemon.shutdowns.get(), lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `wrapper cold launch starts the unit and returns the actual endpoint`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        daemon.close()
        val ctl = FakeSystemctl(active = false, onStart = { daemon.serveAgain(GATEWAY_VERSION) })
        try {
            val launch = command(tmp, daemon.port, ctl).ensureLaunch()
            assertEquals(daemon.port, launch?.controlPort, lines.toString())
            assertEquals(tmp.resolve(LEGACY_STATE), launch?.stateDir)
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a failed wrapper handover cannot restart the new unit generation`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(
            active = true,
            onSignal = { daemon.process = ""","pid":202,"launcher":"$SHIM_VERSION"""" },
            onRestart = { daemon.version = GATEWAY_VERSION },
        )
        try {
            assertEquals(null, command(tmp, daemon.port, ctl).ensureLaunch())
            assertEquals(OLD, daemon.version)
            assertTrue(lines.any { "did not take over" in it }, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a legacy launcher is replaced by a whole unit restart`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"shim-0"""" }
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = GATEWAY_VERSION })
        try {
            val launch = command(tmp, daemon.port, ctl).ensureLaunch()
            assertEquals(daemon.port, launch?.controlPort, lines.toString())
            assertEquals(0, daemon.shutdowns.get())
            assertFalse(lines.any { "beside the running one" in it })
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a wrapper shutdown carries the first observed PID to the receiver`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            replacedAtPost = true
        }
        try {
            val launch = command(tmp, daemon.port, FakeSystemctl(active = false)).ensureLaunch()
            assertEquals(null, launch)
            assertEquals(0, daemon.shutdowns.get())
            assertTrue(lines.any { "no longer the standalone target" in it }, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a separate port under this home keeps its own running daemon`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(GATEWAY_VERSION)
        val ctl = FakeSystemctl(active = true, environment = "HOME=$tmp\nSPLICE_CONTROL_PORT=${daemon.port - 1}\n")
        val selectors = mapOf("SPLICE_CONTROL_PORT" to daemon.port.toString())
        try {
            val launch = command(tmp, daemon.port, ctl, selectors).ensureLaunch()
            assertEquals(daemon.port, launch?.controlPort, lines.toString())
            assertEquals(0, daemon.shutdowns.get())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a session told the unit's own port and state restarts the unit`(@TempDir tmp: Path) {
        val state = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        for (port in listOf("SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT")) {
            val daemon = FakeDaemon(OLD)
            val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
            val told = mapOf(port to daemon.port.toString(), "SPLICE_STATE_DIR" to state.toString())
            try {
                val verb = command(tmp, daemon.port, ctl, told)
                assertEquals(RestartResult.DONE, verb.restart(NEW, waitForCompactions = false), "$port: $lines")
                assertEquals(0, daemon.shutdowns.get(), "$port: $lines")
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `an XDG config root that is the unit's own does not stop a stale launch from rolling it`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(
            active = true,
            onSignal = {
                daemon.process = ""","pid":202,"launcher":"$SHIM_VERSION""""
                daemon.version = GATEWAY_VERSION
            },
        )
        try {
            val xdg = mapOf("XDG_CONFIG_HOME" to tmp.resolve(".config").toString())
            val launch = command(tmp, daemon.port, ctl, xdg).ensureLaunch()
            assertEquals(daemon.port, launch?.controlPort, lines.toString())
            assertEquals(0, daemon.shutdowns.get(), lines.toString())
            assertFalse(lines.any { "selects a separate daemon" in it }, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `an XDG config root that is the unit's own lets the restart verb restart the unit`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val xdg = mapOf("XDG_CONFIG_HOME" to tmp.resolve(".config").toString())
            assertEquals(
                RestartResult.DONE,
                command(tmp, daemon.port, ctl, xdg).restart(NEW, waitForCompactions = false),
                lines.toString(),
            )
            assertEquals(0, daemon.shutdowns.get(), lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `an XDG config root with another config on the unit's port still keeps the unit untouched`(
        @TempDir tmp: Path,
    ) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(active = true, onSignal = { daemon.version = GATEWAY_VERSION })
        try {
            val other = Files.createDirectories(tmp.resolve("other-config/splice")).resolve("splice.toml")
            Files.writeString(other, "[daemon]\ncontrol_port = ${daemon.port}\n")
            val xdg = mapOf("XDG_CONFIG_HOME" to tmp.resolve("other-config").toString())
            val verb = command(tmp, daemon.port, ctl, xdg)
            assertEquals(null, verb.ensureLaunch(), lines.toString())
            assertEquals(RestartResult.FAILED, verb.restart(NEW, waitForCompactions = false), lines.toString())
            val acted = ctl.calls.filter { it[0] != "cat" && it[0] != "is-active" }
            assertTrue(acted.isEmpty(), "an isolated config acted on the unit: $acted\n$lines")
            assertEquals(0, daemon.shutdowns.get(), lines.toString())
            assertEquals(OLD, daemon.version)
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a stale daemon that answers without its process id is told apart from no daemon and left up`(
        @TempDir tmp: Path,
    ) {
        for (managed in listOf(true, false)) {
            lines.clear()
            val daemon = FakeDaemon(OLD)
            val ctl = FakeSystemctl(active = managed, onRestart = { daemon.version = GATEWAY_VERSION })
            try {
                val dir = Files.createDirectories(tmp.resolve(if (managed) "managed" else "standalone"))
                assertEquals(null, command(dir, daemon.port, ctl).ensureLaunch(), "managed=$managed: $lines")
                assertTrue(lines.any { "without its process id" in it }, "managed=$managed: $lines")
                val acted = ctl.calls.filter { it[0] != "cat" && it[0] != "is-active" }
                assertTrue(acted.isEmpty(), "managed=$managed acted on the unit: $acted")
                assertEquals(0, daemon.shutdowns.get(), "managed=$managed: $lines")
                assertEquals(OLD, daemon.version)
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `a legacy version without proof of the installation lock cannot authorize a stop`(@TempDir dir: Path) {
        val daemon = FakeDaemon("0.3.2")
        val ctl = FakeSystemctl(active = false)
        try {
            assertEquals(null, command(dir, daemon.port, ctl).ensureLaunch(), lines.toString())
            assertTrue(lines.any { "without its process id" in it }, lines.toString())
            assertEquals(0, daemon.shutdowns.get())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a standalone listener of another installation that declines the shutdown is left as it is`(
        @TempDir tmp: Path,
    ) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            shutdownStatus = 403
        }
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            assertEquals(null, verb.ensureLaunch(), lines.toString())
            assertEquals(OLD, daemon.version)
            assertTrue(lines.any { "REJECTED" in it }, lines.toString())
            assertFalse(lines.any { "SIGTERM" in it || "SIGKILL" in it }, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a refused topology leaves the serving version alone`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = GATEWAY_VERSION })
        try {
            val verb = command(tmp, daemon.port, ctl)
            Files.writeString(tmp.resolve(".config/splice/splice.toml"), "[daemon]\ncontrol_port = not-a-port\n")
            assertEquals(null, verb.ensureLaunch())
            assertEquals(OLD, daemon.version)
            assertEquals(0, daemon.shutdowns.get())
        } finally {
            daemon.close()
        }
    }
}

internal class RestartThroughUnitTest : UnitRestartRig() {
    @Test
    fun `a restart needs consent only when a part newly goes off`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val verb = command(tmp, daemon.port, ctl)
            Files.writeString(
                tmp.resolve(".config/splice/splice.toml"),
                "[daemon]\ncontrol_port = ${daemon.port}\n[server]\nunknown_limit = true\n",
            )
            assertEquals(RestartResult.NEEDS_ANSWER, verb.restart(NEW))
            assertTrue(lines.any { "--leave-out-broken" in it }, lines.toString())
            assertEquals(OLD, daemon.version)
            assertEquals(0, daemon.shutdowns.get())
            daemon.process = ""","switchedOff":[{"part":"server","reason":"unknown_limit"}]"""
            assertEquals(RestartResult.DONE, verb.restart(NEW, waitForCompactions = false), lines.toString())
        } finally {
            daemon.close()
        }
    }

    /** Handing the ports to systemd stops the daemon whole, so this restart cuts what a hand-over would have kept. */
    @Test
    fun `a restart that hands the ports to systemd first waits for every compaction`(@TempDir tmp: Path) {
        val reads = AtomicInteger()
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101,"launcher":"$SHIM_VERSION""""
            heads = COMPACTING_HEAD
            onHeads = { if (reads.incrementAndGet() > 1) heads = NO_HEADS }
        }
        val headsAtStop = CopyOnWriteArrayList<String>()
        val sockets = object : RestartSockets {
            override fun refusal(unit: String, server: ServerAddress?): String? = null
            override fun stopsDaemon(unit: String, listeners: Map<String, ListenerSocketTarget>) = true
            override fun prepare(unit: String, listeners: Map<String, ListenerSocketTarget>) {
                headsAtStop += daemon.heads
            }
        }
        val ctl = FakeSystemctl(
            active = true,
            onSignal = {
                daemon.process = ""","pid":202,"launcher":"$SHIM_VERSION""""
                daemon.version = NEW
            },
        )
        try {
            assertEquals(
                RestartResult.DONE,
                command(tmp, daemon.port, ctl).restart(NEW, sockets = sockets),
                lines.toString(),
            )
            assertEquals(listOf(NO_HEADS), headsAtStop, "the daemon was stopped over a compaction:\n$lines")
        } finally {
            daemon.close()
        }
    }

    /** The default wait leaves a compaction to the hand-over; when no next daemon comes, the unit's restart cuts it. */
    @Test
    fun `a restart whose next daemon never takes over waits for every compaction before the unit restarts whole`(
        @TempDir tmp: Path,
    ) {
        val reads = AtomicInteger()
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101,"launcher":"$SHIM_VERSION""""
            heads = COMPACTING_HEAD
            onHeads = { if (reads.incrementAndGet() > 2) heads = NO_HEADS }
        }
        val headsAtRestart = CopyOnWriteArrayList<String>()
        val ctl = FakeSystemctl(
            active = true,
            onRestart = {
                headsAtRestart += daemon.heads
                daemon.version = NEW
            },
        )
        try {
            assertEquals(RestartResult.DONE, command(tmp, daemon.port, ctl).restart(NEW), lines.toString())
            assertEquals(listOf(NO_HEADS), headsAtRestart, "the unit restarted over a compaction:\n$lines")
        } finally {
            daemon.close()
        }
    }

    /** Such a restart would only end with the healthy daemon stopped and every start after it refused. */
    @Test
    fun `a restart the sockets refuse signals and stops nothing`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val sockets = object : RestartSockets {
            override fun refusal(unit: String, server: ServerAddress?) = "[server] listen names another address"
            override fun stopsDaemon(unit: String, listeners: Map<String, ListenerSocketTarget>) = false
            override fun prepare(unit: String, listeners: Map<String, ListenerSocketTarget>) {
                error("a refused restart must not touch the sockets")
            }
        }
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            assertEquals(
                RestartResult.FAILED,
                command(tmp, daemon.port, ctl).restart(NEW, sockets = sockets),
                lines.toString(),
            )
            assertFalse(ctl.calls.any { it[0] == "kill" || it[0] == "restart" }, ctl.calls.toString())
            assertTrue(lines.any { "[server] listen names another address" in it }, lines.toString())
            assertEquals(OLD, daemon.version)
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `matching the unit's state does not authorize a different home or endpoint`(@TempDir tmp: Path) {
        val state = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        val selectors = mapOf("SPLICE_STATE_DIR" to state.toString())
        val daemon = FakeDaemon(OLD)
        val managers = listOf(
            "HOME=$tmp/other\nSPLICE_CONTROL_PORT=${daemon.port}\nSPLICE_STATE_DIR=$state\n",
            "HOME=$tmp\nSPLICE_CONTROL_PORT=${daemon.port - 1}\n",
        )
        try {
            for (manager in managers) {
                lines.clear()
                val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW }, environment = manager)
                val verb = command(tmp, daemon.port, ctl, selectors)
                assertEquals(RestartResult.FAILED, verb.restart(NEW, waitForCompactions = false), lines.toString())
                assertTrue(lines.any { "not restarting $UNIT" in it }, lines.toString())
                assertEquals(0, daemon.shutdowns.get())
                assertEquals(OLD, daemon.version)
            }
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `an isolated shell cannot stop a managed daemon even on a shared control port`(@TempDir tmp: Path) {
        val root = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        val state = mapOf("SPLICE_STATE_DIR" to root.toString())
        val other = Files.createDirectory(tmp.resolve("other"))
        Files.writeString(other.resolve("mgmt-key"), "other-key")
        val arms = listOf(
            mapOf("SPLICE_STATE_DIR" to other.toString()),
            state + ("SPLICE_JAR" to "other.jar"),
            state + ("SPLICE_SHARE_DIR" to other.toString()),
            state + ("SPLICE_CONFIG" to tmp.resolve(".config/splice/splice.toml").toString()),
        )
        for (selectors in arms) {
            val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
            val ctl = FakeSystemctl(active = true, onSignal = { daemon.version = NEW })
            try {
                val verb = command(tmp, daemon.port, ctl, selectors)
                assertEquals(RestartResult.FAILED, verb.restart(NEW, waitForCompactions = false), "$selectors: $lines")
                assertEquals(0, daemon.shutdowns.get(), "$selectors: $lines")
                assertEquals(OLD, daemon.version)
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `a replacement during the wait must not receive the original daemon's shutdown`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            onHeads = { process = ""","pid":202""" }
        }
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            assertFalse(verb.stopIfRunning(daemon.port, emptyList(), waitForCompactions = false), lines.toString())
            assertEquals(0, daemon.shutdowns.get(), "the replacement received a shutdown:\n$lines")
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a shutdown declined by a replacement aborts the restart without escalation`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            replacedAtPost = true
        }
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            assertFalse(verb.stopIfRunning(daemon.port, emptyList(), waitForCompactions = false), lines.toString())
            assertEquals(0, daemon.shutdowns.get())
            assertTrue(lines.any { "not stopping" in it }, lines.toString())
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a replacement on the inherited port is not escalated against or offered for manual termination`(
        @TempDir tmp: Path,
    ) {
        val daemon = FakeDaemon(OLD).apply {
            process = ""","pid":101"""
            onShutdown = { process = ""","pid":202""" }
        }
        try {
            val verb = command(tmp, daemon.port, FakeSystemctl(active = false))
            assertFalse(verb.stopIfRunning(daemon.port, emptyList(), waitForCompactions = false), lines.toString())
            val said = lines.joinToString("\n")
            assertTrue("pid 202" in said && "pid 101" in said, said)
            assertFalse("SIGTERM" in said || "SIGKILL" in said || "terminate it manually" in said, said)
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `the unit's own daemon is restarted through the unit, never stopped here and the unit started`(
        @TempDir tmp: Path,
    ) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val restarted = command(tmp, daemon.port, ctl).restart(NEW, waitForCompactions = false)
                .let { it == RestartResult.DONE }
            assertTrue(restarted, "the restart must report the new daemon up:\n${lines.joinToString("\n")}")
            assertTrue(listOf("restart", UNIT) in ctl.calls, "systemd was never asked to restart: ${ctl.calls}")
            assertFalse(ctl.calls.any { it[0] == "start" }, "a start on the unit's own daemon: ${ctl.calls}")
            assertEquals(0, daemon.shutdowns.get(), "systemd stops the unit's daemon; the verb must not")
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a daemon the unit is not running is stopped here and the unit started, as before`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = false, onStart = { daemon.serveAgain(NEW) })
        try {
            val restarted = command(tmp, daemon.port, ctl).restart(NEW, waitForCompactions = false)
                .let { it == RestartResult.DONE }
            assertTrue(restarted, "the unit's start must bring the new daemon up:\n${lines.joinToString("\n")}")
            assertEquals(1, daemon.shutdowns.get(), "a daemon outside the unit is stopped by the verb")
            assertTrue(listOf("start", UNIT) in ctl.calls, "the unit was never started: ${ctl.calls}")
            assertFalse(ctl.calls.any { it[0] == "restart" }, "restarting a unit that runs no daemon: ${ctl.calls}")
        } finally {
            daemon.close()
        }
    }

    // Nov 21, 2026: a unit that is starting or stopping its daemon answers `is-active` with "no", as a unit at rest
    // does. RED on the verb before: it took the daemon on the port for nobody's and stopped it from here, by the
    // shutdown route and then by signal, while systemd was still bringing it up or down.
    @Test
    fun `a unit that is starting or stopping its daemon is restarted through the unit, never stopped from here`(
        @TempDir tmp: Path,
    ) {
        for (state in listOf("deactivating", "activating", "reloading")) {
            val daemon = FakeDaemon(OLD)
            val ctl = FakeSystemctl(active = false, onRestart = { daemon.version = NEW })
            try {
                val verb = command(Files.createDirectories(tmp.resolve(state)), daemon.port, ctl) { state }
                val restarted = verb.restart(NEW, waitForCompactions = false)
                    .let { it == RestartResult.DONE }
                val said = lines.joinToString("\n")
                assertTrue(restarted, "a $state unit's restart must report the new daemon up:\n$said")
                assertTrue(listOf("restart", UNIT) in ctl.calls, "systemd was never asked to restart: ${ctl.calls}")
                assertEquals(0, daemon.shutdowns.get(), "the verb stopped the daemon of a $state unit")
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `a unit at rest holds no daemon, so one on the port is stopped here and the unit started`(@TempDir tmp: Path) {
        for (state in listOf("inactive", "failed")) {
            val daemon = FakeDaemon(OLD)
            val ctl = FakeSystemctl(active = false, onStart = { daemon.serveAgain(NEW) })
            try {
                val verb = command(Files.createDirectories(tmp.resolve(state)), daemon.port, ctl) { state }
                assertEquals(
                    RestartResult.DONE,
                    verb.restart(NEW, waitForCompactions = false),
                    lines.joinToString("\n"),
                )
                assertEquals(1, daemon.shutdowns.get(), "a daemon outside a(n) $state unit is stopped by the verb")
                assertTrue(listOf("start", UNIT) in ctl.calls, "the unit was never started: ${ctl.calls}")
                assertFalse(ctl.calls.any { it[0] == "restart" }, "restarting a unit at rest: ${ctl.calls}")
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `a unit whose state cannot be read is asked whether it is active`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val command = command(tmp, daemon.port, ctl) { null }
            assertEquals(RestartResult.DONE, command.restart(NEW, waitForCompactions = false))
            assertTrue(listOf("restart", UNIT) in ctl.calls, "systemd was never asked to restart: ${ctl.calls}")
            assertEquals(0, daemon.shutdowns.get(), "systemd stops the unit's daemon; the verb must not")
        } finally {
            daemon.close()
        }
    }

    // #523: a daemon under the launcher's supervisor says so on /health, and the verb then asks for the next daemon
    // beside it instead of restarting the unit, so an answer in progress is not cut.
    @Test
    fun `a daemon whose launcher starts the next one beside it is not stopped, and the verb says what finishes`(
        @TempDir tmp: Path,
    ) {
        val state = Files.createDirectories(tmp.resolve(LEGACY_STATE))
        val alias = Files.createSymbolicLink(tmp.resolve("alias"), state)
        val shells = listOf(
            emptyMap(),
            mapOf("SPLICE_STATE_DIR" to state.toString()),
            mapOf("CLAUDEX_STATE_DIR" to alias.toString()),
        )
        for (selectors in shells) {
            lines.clear()
            val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
            val ctl = FakeSystemctl(
                active = true,
                onSignal = {
                    daemon.version = NEW
                    daemon.process = ""","pid":202,"launcher":"$SHIM_VERSION""""
                },
            )
            try {
                val verb = command(tmp, daemon.port, ctl, selectors)
                val restarted = verb.restart(NEW, waitForCompactions = false)
                    .let { it == RestartResult.DONE }
                val said = lines.joinToString("\n")
                assertEquals(0, daemon.shutdowns.get(), "$selectors must not take the shutdown route:\n$said")
                assertTrue(restarted, "$selectors: the restart must report the next daemon up:\n$said")
                assertTrue(
                    "An answer or compaction already arriving finishes on the running one, " +
                        "except on a Muse command" in said,
                    said,
                )
                assertFalse("restarting $UNIT" in said, "the unit was restarted whole:\n$said")
            } finally {
                daemon.close()
            }
        }
    }

    @Test
    fun `a next daemon that never takes over ends in the unit's restart, and the verb says so`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"$SHIM_VERSION"""" }
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val restarted = command(tmp, daemon.port, ctl).restart(NEW, waitForCompactions = false)
                .let { it == RestartResult.DONE }
            val said = lines.joinToString("\n")
            assertTrue(restarted, "the unit's restart must still bring the new daemon up:\n$said")
            assertTrue("did not take over; restarting $UNIT instead" in said, said)
        } finally {
            daemon.close()
        }
    }

    // An upgrade can leave an earlier build's launcher supervising: it keeps running what it was written to run, so
    // the unit is restarted whole and the installed launcher starts.
    @Test
    fun `under a launcher from an earlier build the unit is restarted whole`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD).apply { process = ""","pid":101,"launcher":"shim-0"""" }
        val ctl = FakeSystemctl(active = true, onRestart = { daemon.version = NEW })
        try {
            val restarted = command(tmp, daemon.port, ctl).restart(NEW, waitForCompactions = false)
                .let { it == RestartResult.DONE }
            val said = lines.joinToString("\n")
            assertTrue(restarted, "the unit's restart must bring the new daemon up:\n$said")
            assertTrue("restarting $UNIT; a running turn ends with the restart line" in said, said)
            assertFalse("beside the running one" in said, "an earlier launcher was asked for the next daemon:\n$said")
        } finally {
            daemon.close()
        }
    }

    @Test
    fun `a restart systemd refuses is reported with the unit's status and journal`(@TempDir tmp: Path) {
        val daemon = FakeDaemon(OLD)
        val ctl = FakeSystemctl(active = true, restartOk = false)
        try {
            val restarted = command(tmp, daemon.port, ctl).restart(NEW, waitForCompactions = false)
                .let { it == RestartResult.DONE }
            assertFalse(restarted, "a refused restart is a failed restart")
            val said = lines.joinToString("\n")
            assertTrue("journalctl --user -u $UNIT" in said && "systemctl --user status $UNIT" in said, said)
            assertEquals(0, daemon.shutdowns.get(), "a refused restart must not stop the daemon here either")
        } finally {
            daemon.close()
        }
    }
}
