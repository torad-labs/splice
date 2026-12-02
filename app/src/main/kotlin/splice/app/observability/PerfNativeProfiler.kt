package splice.app.observability

import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Only the known installed controller is discovered, using the daemon's launch PATH. No process is started. */
internal object PerfNativeProfiler {
    fun installed(env: EnvReader = EnvReader(System::getenv)): Path? = env("PATH").orEmpty().split(File.pathSeparator)
        .asSequence().filter { it.isNotBlank() }.mapNotNull { directory ->
            try {
                Path.of(directory).takeIf { it.isAbsolute }?.resolve("asprof")
                    ?.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }?.toRealPath()
            } catch (failure: InvalidPathException) {
                HandledFailures.record("perf.native_profiler.path", failure)
                null
            } catch (failure: java.io.IOException) {
                HandledFailures.record("perf.native_profiler.io", failure)
                null
            } catch (failure: SecurityException) {
                HandledFailures.record("perf.native_profiler.security", failure)
                null
            }
        }.firstOrNull()
}
