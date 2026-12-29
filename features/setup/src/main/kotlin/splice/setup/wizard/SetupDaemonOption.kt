package splice.setup.wizard

import splice.core.topology.DaemonConfig
import splice.core.topology.TopologyWriteResult
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyStatePaths
import splice.topology.TopologyWriter
import java.nio.file.Path

/** One option of splice.toml's `[daemon]`, set on what the file holds. */
internal fun interface DaemonOption {
    fun set(daemon: DaemonConfig): DaemonConfig
}

/** Writes a person's answer about the daemon into splice.toml. [env] is setup's own, so the backup of the file lands
 *  in the state folder that file names. */
internal class SetupDaemonOption(private val env: EnvReader) {
    /** [option] written under `[daemon]` in [path] with everything else kept; why not, or null once it is. A failure
     *  is recorded as [failure]. */
    fun save(path: Path, failure: String, option: DaemonOption): String? {
        val result = Cancellables.runCatchingBestEffort {
            val current = TopologyLoader.read(path)
            val backups = TopologyStatePaths(env).of(current).configBackupsDir
            val writer = TopologyWriter(path, backups, TopologyParse(TopologyLoader::parse))
            writer.write(current.copy(daemon = option.set(current.daemon)), writer.tree(current))
        }.onFailure { HandledFailures.record(failure, it) }
        val refused = result.getOrNull() as? TopologyWriteResult.Refused
        return refused?.findings?.joinToString("; ") { it.text() }
            ?: result.exceptionOrNull()?.let(SafeFailureText::render)
    }
}
