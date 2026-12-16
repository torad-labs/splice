package splice.provider.antigravity

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.PathProbe
import splice.core.util.SafeFailureText
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Resolves the ACP command for each fresh process. */
public fun interface AgyLaunchCommand {
    public fun command(): List<String>
}

/** PATH wins. Socket-activated services may lack Google's install directory on PATH. */
public class AgyProgram(
    private val env: EnvReader = EnvReader(System::getenv),
    private val home: Path = UserHome.dir(env),
) : AgyLaunchCommand {
    private val local = home.resolve(".local/bin/agy").toAbsolutePath()

    /** Look again on every launch: agy can be installed or replaced while the daemon is running. */
    public fun find(): Path? = candidates().firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

    private fun candidates(): Sequence<Path> = env("PATH").orEmpty().splitToSequence(File.pathSeparatorChar)
        .filter(String::isNotBlank)
        .mapNotNull(PathProbe::spelled)
        .filter(Path::isAbsolute)
        .map { it.resolve("agy") }
        .plus(sequenceOf(local))

    /** Keep a non-runnable candidate for the OS diagnostic, never search a project's working directory. */
    override fun command(): List<String> {
        val binary = find() ?: candidates().firstOrNull { Files.exists(it) } ?: local
        return listOf(binary.toString(), "acp")
    }
}

/** ProcessBuilder can quote private arguments and paths. Diagnose the launch without copying its message. */
internal object AgyStartFailure {
    fun reason(command: List<String>, cwd: Path, failure: IOException): String {
        val binary = PathProbe.spelled(command.first())?.takeIf(Path::isAbsolute)
        return when {
            !Files.isDirectory(cwd) -> "working directory unavailable"
            binary != null && Files.notExists(binary) -> "agy not found; check PATH and ~/.local/bin"
            binary != null && !Files.isRegularFile(binary) -> "agy is not a regular file"
            binary != null && !Files.isExecutable(binary) -> "permission denied: agy is not executable"
            else ->
                "process launch failed; check the agy installation and working directory" +
                    SafeFailureText.site(failure)
        }
    }
}
