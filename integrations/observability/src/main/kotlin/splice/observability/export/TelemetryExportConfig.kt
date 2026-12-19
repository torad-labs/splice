package splice.observability.export

import splice.core.config.SpliceConfig
import splice.core.perf.PerfExportValidation

/** Reads the operator telemetry knobs into one export configuration. */
public class TelemetryExportConfig(private val config: SpliceConfig) {
    public fun read(): PerfExportConfig = PerfExportConfig(
        prometheus = config.telemetryPrometheusEnabled,
        endpoint = config.telemetryOtlpEndpoint.takeIf(String::isNotEmpty),
        protocol = config.telemetryOtlpProtocol,
        headers = requireNotNull(PerfExportValidation.parseHeaders(config.telemetryOtlpHeaders)),
        signals = requireNotNull(PerfExportValidation.parseSignals(config.telemetryOtlpSignals)),
    )
}
