// A daemon can answer every health probe after rollback without inheriting a single listening socket.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.lifecycle.units.DAEMON_UNIT_NAME
import splice.lifecycle.units.DaemonUnit
import splice.lifecycle.units.ListenerSocketTarget
import splice.lifecycle.units.ListenerSockets
import splice.lifecycle.units.SpliceUnits
import splice.lifecycle.units.UserManagerStandIn
import java.nio.file.Files
import java.nio.file.Path

private const val CONTROL = "splice-control.socket"
private const val HEAD = "splice-head-one.socket"
private const val PRIOR = "1.0.0"

internal class UpgradeSocketRollbackTest : UpgradeRig() {
    @TempDir
    lateinit var home: Path

    private val manager by lazy { UserManagerStandIn(home) }
    private val units by lazy { SpliceUnits(manager.data, manager.config, manager.record, out, manager.command) }
    private val sockets by lazy { ListenerSockets(units, out) { "/user.slice/upgrade.scope" } }
    private val listeners by lazy {
        sockets.templates(
            mapOf("control" to 3096, "head-one" to 3099, "head-two" to 3102, "head-three" to 3103),
        )
    }
    private val service: Path
        get() = manager.config.resolve(DAEMON_UNIT_NAME).takeIf { Files.exists(it) }
            ?: manager.data.resolve(DAEMON_UNIT_NAME)
    private val launcher by lazy { home.resolve("bin/splice") }
    private var serving: String? = INSTALLED
    private var inherited = emptySet<String>()
    private var failOnCandidate = emptySet<String>()
    private var failServiceOnCandidate = false
    private var startLimited = false
    private var overrideOnFailure: String? = null

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a refused candidate restores the original listeners before Java takes their ports`() {
        val intact = install()
        failOnCandidate = listeners.keys

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("did not answer after the restart" in said, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(listeners.keys, inherited, "the restored daemon self-bound despite green health\n$said")
        assertEquals(listeners.keys + DAEMON_UNIT_NAME, manager.running())
        assertEquals(emptySet<String>(), manager.enabled(), "activation must not change login policy")
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals(PRIOR, link(home, "previous"))
        assertEquals("old-jar", read(home, "splice.jar"))
        assertEquals(STOCK, read(home, "splice-launch"))
        assertIntact(intact)
    }

    @Test
    fun `a release whose heads no longer serve rolls back without interrupting healthy sockets`() {
        val intact = install()
        afterReady = false

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("never said its heads were ready" in said, said)
        assertTrue("restarted, serving $INSTALLED" in said, said)
        assertEquals(listeners.keys, inherited)
        assertFalse("handing splice's ports" in said, said)
        assertEquals(emptySet<String>(), manager.enabled())
        assertIntact(intact)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a failed explicit rollback restores only previously active owned TCP sockets`() {
        val intact = install()
        val overridden = "splice-head-two.socket"
        val custom = Files.writeString(manager.config.resolve(overridden), "[Socket]\nListenStream=127.0.0.1:4102\n")
        val changed = "splice-head-three.socket"
        val directory = Files.createDirectories(manager.config.resolve("$changed.d"))
        val dropIn = Files.writeString(directory.resolve("override.conf"), "[Socket]\nBacklog=512\n")
        val foreign = "splice-head-foreign.socket"
        val foreignFile = Files.writeString(manager.data.resolve(foreign), "[Socket]\nListenStream=/tmp/foreign\n")
        val hub = "splice-mcp-front.socket"
        val hubFile = Files.writeString(
            manager.data.resolve(hub),
            "# splice-owned unit\n[Socket]\nListenStream=/tmp/hub\n",
        )
        manager.activate(foreign)
        manager.activate(hub)
        manager.fail(setOf(HEAD))
        failOnCandidate = setOf(CONTROL, overridden, changed, foreign, hub)
        val extras = listOf(custom, dropIn, foreignFile, hubFile).associateWith { Files.readAllBytes(it) }

        val (ok, said) = upgrade("--rollback")

        assertFalse(ok, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(setOf(CONTROL), inherited, said)
        assertEquals(setOf(CONTROL, DAEMON_UNIT_NAME), manager.running(), said)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals(PRIOR, link(home, "previous"))
        assertIntact(intact + extras)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an override appearing during a failure is not started or reported as restored on green health`() {
        install()
        failOnCandidate = setOf(HEAD)
        overrideOnFailure = HEAD

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertEquals(INSTALLED, serving, said)
        assertFalse(HEAD in manager.running())
        assertEquals("/dev/null", Files.readSymbolicLink(manager.config.resolve(HEAD)).toString())
        assertTrue(HEAD in said && "socket activation" in said, said)
        assertFalse("restarted, serving $INSTALLED" in said, said)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a service switched to a similarly named launcher during failure is left alone`() {
        install()
        failOnCandidate = listeners.keys
        overrideOnFailure = DAEMON_UNIT_NAME

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("could not confirm $DAEMON_UNIT_NAME" in said, said)
        assertTrue(manager.running().isEmpty(), said)
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals(PRIOR, link(home, "previous"))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the managed service restores a lost head alongside the listeners that survived`() {
        val intact = install(managed = true)
        failOnCandidate = setOf(HEAD)

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(listeners.keys, inherited, said)
        assertEquals(listeners.keys + DAEMON_UNIT_NAME, manager.running(), said)
        assertTrue("restarted, serving $INSTALLED" in said, said)
        assertIntact(intact)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a working upgrade leaves the sockets available to the new daemon`() {
        val intact = install(managed = true)

        val (ok, said) = upgrade()

        assertTrue(ok, said)
        assertEquals(reportedVersion, serving, said)
        assertEquals(listeners.keys, inherited, said)
        assertEquals(INSTALLED, link(home, "previous"))
        assertIntact(intact)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a failed non-socket systemd service clears start-limit and recovers under systemd`() {
        val intact = install(withSockets = false)
        failServiceOnCandidate = true

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("restarted, serving $INSTALLED" in said, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(setOf(DAEMON_UNIT_NAME), manager.running(), "rollback left systemd down\n$said")
        assertFalse(startLimited, "start-limit was not cleared before restarting\n$said")
        assertEquals(INSTALLED, link(home, "current"))
        assertEquals(PRIOR, link(home, "previous"))
        assertIntact(intact)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a failed service with surviving sockets clears start-limit and re-inherits them`() {
        val intact = install()
        failServiceOnCandidate = true

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("restarted, serving $INSTALLED" in said, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(listeners.keys, inherited, said)
        assertEquals(listeners.keys + DAEMON_UNIT_NAME, manager.running(), said)
        assertFalse(startLimited, said)
        assertIntact(intact)
    }

    /** Every boot refuses a `server` socket on another address than `[server] listen`, so an upgrade that restarted
     *  the daemon there would leave none serving, and would blame the release for it. */
    @Test
    fun `a server address moved since systemd took its port refuses the upgrade before anything changes`() {
        install()
        movedServer(held = "127.0.0.1")

        val (ok, said) = upgrade()

        assertFalse(ok, said)
        assertTrue("[server] listen names 0.0.0.0" in said && "`splice restart`" in said, said)
        assertEquals(INSTALLED, serving, said)
        assertEquals(INSTALLED, link(home, "current"))
        assertFalse(UpgradeLayout(env(home, "")).rejected.has(reportedVersion), said)
    }

    @Test
    fun `a server socket the next daemon would accept does not refuse the upgrade`() {
        install()
        movedServer(held = "::")

        val (ok, said) = upgrade()

        assertTrue(ok, said)
        assertEquals(reportedVersion, serving, said)
    }

    /** The sockets belong to splice.service's install, and no daemon of another one is handed them. */
    @Test
    fun `another install's server socket does not refuse this install's upgrade`() {
        install()
        movedServer(held = "127.0.0.1")
        Files.writeString(service, "[Service]\nExecStart=$home/other/bin/splice daemon\n")

        val (_, said) = upgrade()

        assertFalse("[server] listen names" in said, said)
        assertEquals(reportedVersion, link(home, "current"), said)
    }

    /** systemd holds the team server's port on [held], and splice.toml now names 0.0.0.0. */
    private fun movedServer(held: String) {
        val server = sockets.templatesFor(mapOf("server" to ListenerSocketTarget(3443, held)))
        units.lay(server)
        server.keys.forEach(manager::activate)
        Files.writeString(
            home.resolve(".config/splice/splice.toml"),
            "[daemon]\ncontrol_port = 1\n\n[server]\nlisten = \"0.0.0.0:3443\"\ncommands = [\"one\"]\n",
        )
    }

    private fun install(managed: Boolean = false, withSockets: Boolean = true): Map<Path, ByteArray> {
        val config = flatInstall(home)
        pristine(home)
        val releases = home.resolve("share/releases")
        Files.copy(home.resolve("share/splice.jar"), releases.resolve("$INSTALLED/splice.jar"))
        Files.createSymbolicLink(releases.resolve("current"), Path.of(INSTALLED))
        val prior = Files.createDirectories(releases.resolve(PRIOR))
        Files.writeString(prior.resolve("splice.jar"), "prior-jar")
        Files.writeString(prior.resolve("splice-launch"), NEWER)
        Files.createSymbolicLink(releases.resolve("previous"), Path.of(PRIOR))
        Files.createDirectories(launcher.parent)
        Files.createSymbolicLink(launcher, home.resolve("share/splice-launch"))
        Files.createDirectories(manager.config)
        if (managed) {
            val bytes = requireNotNull(DaemonUnit(home.resolve("jdk"), launcher).bytes())
            units.lay(mapOf(DAEMON_UNIT_NAME to bytes))
        } else {
            Files.writeString(manager.config.resolve(DAEMON_UNIT_NAME), "[Service]\nExecStart=$launcher daemon\n")
        }
        val socketFiles = if (withSockets) {
            units.lay(listeners)
            listeners.keys.forEach(manager::activate)
            listeners.mapKeys { manager.data.resolve(it.key) }
        } else {
            emptyMap()
        }
        manager.activate(DAEMON_UNIT_NAME)
        return config + (service to Files.readAllBytes(service)) + socketFiles
    }

    private fun upgrade(vararg args: String): Pair<Boolean, String> {
        val env = env(home, release(home))
        val daemon = UpgradeDaemon(
            out,
            UpgradeProcess { cmd, _ -> runCommand(cmd) },
            { InflightRead.NoDaemon },
            restartVerb = {
                inherited = emptySet()
                serving = link(home, "current")
                true
            },
            status = DaemonStatusRead(
                health = { serving?.let { DaemonHealth(it, ready = it == INSTALLED || afterReady) } },
                sockets = sockets,
            ),
            pacing = UpgradePacing(pollMs = 1, confirmPollMs = 1),
            userUnit = DAEMON_UNIT_NAME,
        )
        val command = UpgradeCommand(
            out,
            env,
            daemon,
            release = UpgradeRelease(out, JdkUpgradeFetch(), process(), "java"),
            wrapper = UpgradeWrapper(out, process()),
            layout = UpgradeLayout(env, daemonUnits = units),
        )
        return captured { command.upgrade(args.toList() + "--now") }
    }

    private fun runCommand(cmd: List<String>): UpgradeExit = when (cmd.getOrNull(2)) {
        "show" -> {
            val exec = Files.readAllLines(service).single { it.startsWith("ExecStart=") }.substringAfter('=')
            UpgradeExit(0, "{ path=${exec.substringBefore(' ')} ; argv[]=$exec ; }")
        }
        "is-active" -> if (DAEMON_UNIT_NAME in manager.running()) UpgradeExit(0, "active") else UpgradeExit(3, "failed")
        "reset-failed" -> UpgradeExit(0, "").also { startLimited = false }
        "restart", "start" -> launch()
        else -> java(cmd)
    }

    /** Only sockets held at daemon startup can be inherited. A later start cannot take a port Java bound. */
    private fun launch(): UpgradeExit {
        if (startLimited) return UpgradeExit(1, "start-limit-hit")
        val version = link(home, "current")
        val failCandidate = failOnCandidate.isNotEmpty() || failServiceOnCandidate
        if (version != INSTALLED && failCandidate) {
            manager.fail(failOnCandidate + DAEMON_UNIT_NAME)
            if (failServiceOnCandidate) startLimited = true
            when (overrideOnFailure) {
                HEAD -> Files.createSymbolicLink(manager.config.resolve(HEAD), Path.of("/dev/null"))
                DAEMON_UNIT_NAME -> Files.writeString(service, "[Service]\nExecStart=$home/share/splice-launch.alt\n")
            }
            serving = null
            return UpgradeExit(1, "service-start-limit-hit")
        }
        inherited = manager.running().intersect(listeners.keys)
        manager.activate(DAEMON_UNIT_NAME)
        serving = version
        return UpgradeExit(0, "")
    }
}
