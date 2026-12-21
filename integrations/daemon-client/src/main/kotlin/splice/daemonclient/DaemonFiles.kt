package splice.daemonclient

import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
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

/** Resolves the executable rather than a test runner or IDE pathing jar. */
public class ExecutableJar(
    private val resource: String,
    private val output: TerminalOutput,
    private val errors: TerminalOutput,
) {
    private val files = DaemonFiles()

    /** Relaunch this very build. The class loader resolves [resource] in the jar containing
     *  the executable, or in an exploded classes directory (a dev build) where we use the installed copy.
     *  HD-18: java.class.path describes the launcher, not this class. Even a single jar can be an IDE or
     *  JUnit pathing wrapper whose manifest points at the real classes but lacks splice's Main-Class. */
    public fun path(): Path? {
        val loc = files.runningJar(resource).onFailure {
            errors.line(
                "splice: the running jar's own location did not parse (${SafeFailureText.render(it)}); " +
                    "reading the installed copy instead",
            )
        }.getOrNull()
        if (loc != null) return loc
        // DR-70: an unreadable installed jar is not a dev build. Return it so a launch reports the
        // actual access error rather than telling the operator that splice isn't installed.
        val installed = files.installedJar() ?: return null
        installed.failure?.let {
            output.line(
                "splice: ${installed.path} unreadable (${SafeFailureText.render(it)}); " +
                    "treating it as the installed jar; commands may fail until access is fixed",
            )
        }
        return installed.path
    }
}
