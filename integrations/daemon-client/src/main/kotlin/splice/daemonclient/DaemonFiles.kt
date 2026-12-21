package splice.daemonclient

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.topology.TopologyLoader
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths

/** A denied stat is not absence: let the consumer try the file and let the CLI report the failure. */
public data class DaemonFile(val path: Path, val failure: Throwable?)

/** File probes for launching the current build and reporting its credentials. */
public class DaemonFiles {
    /** Locate the executable's own class, not the launcher's potentially unrelated pathing jar. */
    public fun runningJar(resource: String): Result<Path?> = Cancellables.runCatchingCancellable {
        ClassLoader.getSystemResource(resource)
            ?.takeIf { it.protocol == "jar" }
            ?.let { URI.create(it.path.substringBefore("!/")) }
            ?.takeIf { it.scheme == "file" }
            ?.let(Paths::get)
    }

    public fun installedJar(): DaemonFile? =
        present(UserHome.dir().resolve(".local").resolve("share").resolve("splice").resolve("splice.jar"))

    public fun credential(authFile: String): DaemonFile? = present(Paths.get(TopologyLoader.expandHome(authFile)))

    public fun accessFailure(path: Path): Throwable? =
        Cancellables.runCatchingCancellable { Files.getLastModifiedTime(path) }.exceptionOrNull()

    private fun present(path: Path): DaemonFile? {
        val failure = accessFailure(path)
        if (failure is NoSuchFileException && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        return DaemonFile(path, failure)
    }
}
