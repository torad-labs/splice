package splice.storage.process

import splice.core.util.EnvReader
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Inspect files in PATH order without running them. An empty entry never searches the working directory. */
public class ExecutablePath(private val invalidEntry: String = "executable_path.invalid") {
    public fun directories(env: EnvReader): Sequence<Path> =
        env("PATH").orEmpty().splitToSequence(File.pathSeparatorChar)
            .filter(String::isNotBlank)
            .mapNotNull { entry ->
                try {
                    Path.of(entry)
                } catch (failure: InvalidPathException) {
                    splice.core.util.HandledFailures.record(invalidEntry, failure)
                    null
                }
            }

    public fun isProgram(path: Path): Boolean = Files.isRegularFile(path) && Files.isExecutable(path)

    public fun find(name: String, env: EnvReader): Path? =
        directories(env).map { it.resolve(name) }.firstOrNull(::isProgram)
}
