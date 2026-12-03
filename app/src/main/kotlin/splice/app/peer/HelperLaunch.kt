// NEW: peer messaging, package B (docs/specs/peer-messaging.md 4.1) — how the daemon starts a peer, moved out of
// PeerSupervisor.kt: where peers live, which build serves them, and the detached command line. Since Oct 28, 2026
// (replacing the java process per peer) one peer-host process serves every peer: a start asks it for
// the peer, and starts the host only when none of this build runs, after asking one of an older build to make way.
// Under a systemd unit the host runs in its own `systemd-run --user --scope`, because a process left in
// splice.service's cgroup is killed with the unit (KillMode=mixed), and that scope goes in the mcpSlice slice with the
// hub's holders, where splice's processes outside its unit live; elsewhere it runs under setsid. Every standard
// stream is discarded.
package splice.app.peer

import splice.app.console.INVOCATION_ID
import splice.control.mcp.APP_MCP_SLICE
import splice.core.GATEWAY_VERSION
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.sessions.peer.helper.HelperFile
import splice.sessions.peer.helper.HelperFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** The jar's one process entry, Main.kt: LayerMapLawTest allows no second `main` in :app, so the host starts there. */
internal const val HELPER_MAIN_CLASS = "splice.app.MainKt"

/** The command Main.kt hands to PeerHostRun, the one process that serves every peer; a name no user command takes. */
internal const val PEER_HOST_COMMAND = "peer-host"

/** Where the daemon keeps peers: the settings and state folders, the registry folders, the runtime folder, and the
 *  systemd slice the host's scope runs in under a unit (the mcpSlice knob, beside the MCP hub's holders). */
internal data class PeerPlaces(
    val settingsDir: Path,
    val stateDir: Path,
    val registryDirs: List<Path>,
    val runtimeDir: Path?,
    val slice: String = APP_MCP_SLICE,
)

/** Identifies the daemon's build and the classpath used to spawn `peer-host`. */
internal interface PeerBuildSource {
    fun current(): String

    fun classPath(): String
}

/** The build a daemon or helper runs: the release and the jar it was started from. Snapshotted once at construction
 *  so replacing `splice.jar` on disk while a daemon is still running does not invalidate its own live `peer-host`
 *  before the daemon restarts. */
internal class PeerBuild(
    private val jarClassPath: String = System.getProperty("java.class.path").orEmpty(),
) : PeerBuildSource {
    private val snapshot: String = compute()

    override fun current(): String = snapshot

    /** The jar this process runs from, for a helper's class path. */
    override fun classPath(): String = jarClassPath

    private fun compute(): String {
        val jar = jarClassPath.split(File.pathSeparator).firstOrNull().orEmpty()
        val stamp = Cancellables.runCatchingCancellable {
            val path = Path.of(jar)
            "${Files.size(path)}-${Files.getLastModifiedTime(path).toMillis()}"
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record("peer.build.stat_jar", failure)
                "unknown"
            },
        )
        return "$GATEWAY_VERSION+$stamp"
    }
}

/** Sends a graceful or forced termination signal to an older-build `peer-host` pid. */
internal fun interface HostSignaller {
    fun signal(pid: Long, force: Boolean)
}

/** Spawns the detached `peer-host` process command. */
internal fun interface HostProcessStarter {
    fun start(command: List<String>): Process
}

/** Asks the peer host for peers, and starts the host, detached from the daemon. */
internal class HelperLaunch(
    private val places: PeerPlaces,
    private val env: EnvReader,
    private val build: PeerBuildSource = PeerBuild(),
    private val clock: WallClock = WallClock { System.currentTimeMillis() },
    private val signaller: HostSignaller = HostSignaller { pid, force ->
        ProcessHandle.of(pid).ifPresent { process ->
            if (force) process.destroyForcibly() else process.destroy()
        }
    },
    private val starter: HostProcessStarter = HostProcessStarter { command ->
        ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
) {
    private val files = PeerHostFiles(places.stateDir)
    private val helpers = HelperFiles()

    /** The host this launcher last started and its build, so starts in a row start one host per build, and an
     *  older-build host started earlier never suppresses a newer build's takeover. */
    @Volatile
    private var started: StartedHost? = null

    /** The older-build host pid we already asked to exit via SIGTERM, and when, so a stuck host escalates to SIGKILL. */
    @Volatile
    private var signalled: SignalledHost? = null

    /** Asks the host of this build to serve [name], starting that host when none runs; why it could not, or null. */
    fun launch(name: String): String? {
        val current = build.current()
        return Cancellables.runCatchingCancellable {
            files.request(name, current)
            val host = running()
            if (host?.version == current) {
                signalled = null
                return@runCatchingCancellable
            }
            if (host != null) stopOlderHost(host.pid) else signalled = null
            if (!startingCurrent(current)) {
                started = StartedHost(starter.start(detach() + hostCommand(current)), current)
            }
        }.exceptionOrNull()?.let { SafeFailureText.render(it) }
    }

    private fun startingCurrent(current: String): Boolean {
        val pending = started ?: return false
        return pending.version == current && pending.process.isAlive
    }

    private fun stopOlderHost(pid: Long) {
        val now = clock()
        val prior = signalled
        val force = prior != null && prior.pid == pid && now - prior.atMs >= HOST_TERM_GRACE_MS
        if (prior == null || prior.pid != pid) signalled = SignalledHost(pid, now)
        signaller.signal(pid, force)
    }

    /** The host's pid while host.json names a host that runs, for the supervisor's SIGHUP. */
    fun hostPid(): Long? = running()?.pid

    /** host.json's host while its pid runs with the procStart it recorded, judged as a helper.json is. */
    private fun running(): HostFile? = files.host()?.takeIf { host ->
        helpers.alive(HelperFile(host.pid, host.procStart, socket = "", host.startedAt, host.version))
    }

    private fun hostCommand(current: String): List<String> {
        val java = ProcessHandle.current().info().command().orElse("java")
        val registries = places.registryDirs.flatMap { listOf("--registry", it.toString()) }
        val runtime = places.runtimeDir?.let { listOf("--runtime", it.toString()) }.orEmpty()
        return listOf(java, "-Xmx128m", "-XX:+UseSerialGC", "-cp", build.classPath(), HELPER_MAIN_CLASS) +
            listOf(PEER_HOST_COMMAND) +
            listOf(PEER_SETTINGS_FLAG, places.settingsDir.toString(), PEER_STATE_FLAG, places.stateDir.toString()) +
            registries + runtime + listOf(PEER_BUILD_FLAG, current)
    }

    /** Its own systemd scope in splice's slice under a unit, so the unit's restart never reaches it and it is not left
     *  in the session's generic app.slice; its own session elsewhere. */
    private fun detach(): List<String> = when {
        !env(INVOCATION_ID).isNullOrBlank() && onPath("systemd-run") ->
            listOf(
                "systemd-run",
                "--user",
                "--scope",
                "--quiet",
                "--unit=splice-peer-host-${System.nanoTime()}",
                "--slice=${places.slice}",
                "--",
            )
        onPath("setsid") -> listOf("setsid")
        else -> emptyList()
    }

    private fun onPath(binary: String): Boolean = env("PATH").orEmpty().split(File.pathSeparator)
        .any { dir -> dir.isNotEmpty() && Files.isExecutable(Path.of(dir, binary)) }
}

private data class StartedHost(val process: Process, val version: String)

private data class SignalledHost(val pid: Long, val atMs: Long)

// why: a healthy older-build peer-host drains and releases host.lock within 5 s; if it is still alive past 10 s,
// escalate from SIGTERM to SIGKILL so the newer build's host never starves on host.lock.
internal const val HOST_TERM_GRACE_MS: Long = 10_000L
