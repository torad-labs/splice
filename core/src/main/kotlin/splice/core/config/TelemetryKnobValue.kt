package splice.core.config

import splice.core.perf.export.PerfExportConfig
import splice.core.perf.export.PerfExportValidation
import java.net.URI

/** Telemetry settings become one export configuration, including endpoint/protocol compatibility. */
internal object TelemetryKnobValue {
    fun export(config: SpliceConfig): PerfExportConfig = PerfExportConfig(
        prometheus = config.telemetryPrometheusEnabled,
        endpoint = config.telemetryOtlpEndpoint.takeIf(String::isNotEmpty),
        protocol = config.telemetryOtlpProtocol,
        headers = requireNotNull(PerfExportValidation.parseHeaders(config.telemetryOtlpHeaders)),
        signals = requireNotNull(PerfExportValidation.parseSignals(config.telemetryOtlpSignals)),
    )

    fun rejectCombination(
        applied: MutableMap<String, Any?>,
        baseline: Map<String, Any?>,
    ): Map<String, String> {
        val changed = applied.keys.filter { it in ENDPOINT_KEYS }
        if (changed.isEmpty()) return emptyMap()
        val candidate = baseline + applied.mapValues { (key, value) -> value ?: knobsByKey[key]?.default }
        val endpoint = candidate[Knob.TELEMETRY_OTLP_ENDPOINT.key] as? String ?: ""
        val grpc = candidate[Knob.TELEMETRY_OTLP_PROTOCOL.key] == "grpc"
        val badPath = endpoint.isNotEmpty() && URI(endpoint).path.orEmpty() !in setOf("", "/")
        if (!grpc || !badPath) return emptyMap()
        return changed.associateWith {
            applied.remove(it)
            "gRPC telemetry endpoint cannot have a path"
        }
    }
}

private val ENDPOINT_KEYS = setOf(Knob.TELEMETRY_OTLP_ENDPOINT.key, Knob.TELEMETRY_OTLP_PROTOCOL.key)
