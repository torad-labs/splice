package splice.lifecycle.start

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HealthProcess
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.storage.process.LinuxProc
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption

/** A handover changes the PID, but the successor must hold this installation's daemon lock to serve. */
internal class LastLaunch(val target: LaunchTarget, private val pid: Long?) {
    fun owns(process: HealthProcess?): Boolean {
        val serving = process?.pid ?: return false
        return serving == pid || LinuxProc().holdsWriteLock(serving, target.state.daemonLockFile)
    }
}

/** The default installation can re-use discovery, never a stop decision. A changed file, selector,
 *  layout or process forces another JVM resolution. The two digests contain no configuration text. */
internal class WarmLaunch(private val env: EnvReader) {
    private val paths = StatePaths(envReader = env)
    private val before = fingerprint()

    /** Only for contacting an existing daemon. Never stop or launch a process at a remembered port. */
    fun last(): LastLaunch? {
        if ((harnessSelectors + "SPLICE_SUPERVISOR_UNIT").any { !env(it).isNullOrEmpty() }) return null
        val file = paths.stateDir.resolve("launch-target")
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        val last = Cancellables.runCatchingCancellable { Files.readString(file) }
            .onFailure { HandledFailures.record("launcher.warmTarget.read", it) }.getOrNull() ?: return null
        val fields = last.split(' ')
        val pid = fields.first().toLongOrNull()?.takeIf { it > 0 }
        val port = fields.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: return null
        return LastLaunch(LaunchTarget(paths, port), pid)
    }

    fun remember(target: LaunchTarget, serving: HealthProcess?) {
        if (before == null || paths.stateDir.toAbsolutePath() != target.stateDir) return
        val process = serving ?: DaemonProbe.healthView(target.controlPort)?.process
        val pid = process?.pid ?: return
        if (before == fingerprint() && Files.isRegularFile(paths.mgmtKeyFile)) {
            Cancellables.runCatchingCancellable {
                SecureFile.writeAtomic0600(
                    paths.stateDir.resolve("launch-target"),
                    "$pid ${target.controlPort} $before\n",
                )
            }.onFailure { HandledFailures.record("launcher.warmTarget.write", it) }
        }
    }

    private fun fingerprint(): String? {
        if ((harnessSelectors + "SPLICE_SUPERVISOR_UNIT").any { !env(it).isNullOrEmpty() }) return null
        val config = TopologyLoader.currentDigest(TopologyLoader.configPath(env)) ?: return null
        val state = if (Files.notExists(paths.configFile, LinkOption.NOFOLLOW_LINKS)) {
            "-"
        } else {
            TopologyLoader.currentDigest(paths.configFile)
        }
        return state?.let { "$config $it" }
    }
}

// why: highest usable TCP port in the launch record.
private const val MAX_PORT = 65_535
