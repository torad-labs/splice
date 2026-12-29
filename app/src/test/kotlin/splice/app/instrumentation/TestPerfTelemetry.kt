package splice.app.instrumentation

import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.usage.alerts.AlertStore
import splice.usage.observability.PerfTelemetry
import splice.usage.sources.PerfSourceFiles
import java.nio.file.Path

/** Builds a daemon's telemetry over a test's own folder. Each call is a new owner, which its test starts and closes. */
internal object TestPerfTelemetry {
    fun over(directory: Path): PerfTelemetry {
        val paths = StatePaths(baseOverride = directory)
        return PerfTelemetry(
            ConfigService(paths, envReader = EnvReader { null }),
            setOf("one"),
            PerfSourceFiles(paths),
            AlertStore(directory.resolve("alerts.json")),
            LogSink {},
        )
    }
}
