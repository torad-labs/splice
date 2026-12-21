package splice.usage.observability

import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.io.PathProbe
import splice.storage.process.ExecutablePath
import java.nio.file.Path

/** Only the known installed controller is discovered, using the daemon's launch PATH. No process is started. */
internal object PerfNativeProfiler {
    fun installed(env: EnvReader = EnvReader(System::getenv)): Path? =
        ExecutablePath().directories(env).filter(Path::isAbsolute).firstNotNullOfOrNull { directory ->
            try {
                directory.resolve("asprof").takeIf(ExecutablePath()::isProgram)?.let(PathProbe::resolved)
            } catch (failure: SecurityException) {
                HandledFailures.record("perf.native_profiler.security", failure)
                null
            }
        }
}
