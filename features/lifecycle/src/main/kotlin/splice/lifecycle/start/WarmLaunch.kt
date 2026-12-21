package splice.lifecycle.start

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HealthProcess
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption

/** The default installation can re-use discovery, never a stop decision. A changed file, selector,
 *  layout or process forces another JVM resolution. The two digests contain no configuration text. */
internal class WarmLaunch(private val env: EnvReader) {
    private val paths = StatePaths(envReader = env)
    private val before = fingerprint()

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
