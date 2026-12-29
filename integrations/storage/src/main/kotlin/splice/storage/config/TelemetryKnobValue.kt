package splice.storage.config

import splice.core.config.Knob
import splice.core.config.knobsByKey
import java.net.URI

/** Telemetry settings checked as one combination before a PATCH is applied. */
internal object TelemetryKnobValue {
    /** [toml] is what a deleted setting falls back to before the knob's default; no variable sets these knobs. */
    fun rejectCombination(
        applied: MutableMap<String, Any?>,
        baseline: Map<String, Any?>,
        toml: Map<String, Any?>,
    ): Map<String, String> {
        val changed = applied.keys.filter { it in ENDPOINT_KEYS }
        if (changed.isEmpty()) return emptyMap()
        val candidate = baseline + applied.mapValues { (key, value) -> value ?: toml[key] ?: knobsByKey[key]?.default }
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
