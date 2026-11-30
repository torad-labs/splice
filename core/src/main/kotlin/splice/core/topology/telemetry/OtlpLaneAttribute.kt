package splice.core.topology.telemetry

import kotlinx.serialization.Serializable
import splice.core.topology.ServerKeyFormat

/** One header projected to [attribute], only when it exactly matches one of the operator's approved [values]. */
@Serializable
public data class OtlpLaneAttribute(
    val attribute: String = "",
    val values: List<String> = emptyList(),
) {
    /** Only short printable ASCII labels, not recognizable credentials, can become resource attributes. */
    public fun allows(value: String): Boolean = value in values && safeValue(value)

    internal fun hasValidValues(): Boolean =
        values.size in 1..MAX_OTLP_LANE_VALUES && values.toSet().size == values.size && values.all(::safeValue)

    private fun safeValue(value: String): Boolean =
        valueShape.matches(value) && !credentialShape.containsMatchIn(value) &&
            ServerKeyFormat.keysIn(value, scanVariableLengths = false).none()
}

// why: a few dozen stable labels cover lanes such as branches and environments without turning them into per-run IDs.
internal const val MAX_OTLP_LANE_VALUES = 32

// why: short branch and worktree names fit in 64 ASCII bytes, bounding the value copied onto every resource.
internal const val MAX_OTLP_LANE_VALUE_LENGTH = 64

private val valueShape = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,${MAX_OTLP_LANE_VALUE_LENGTH - 1}}")
private val credentialShape = Regex(
    "(?:^|[./_-])(?:spk_|sk[-_]|rk[-_]|gh[pousr]_|github_pat_|glpat[-_]|xox[baprs]-|" +
        "eyJ[A-Za-z0-9_-]+\\.|(?:AKIA|ASIA)[A-Z0-9]{16})",
    RegexOption.IGNORE_CASE,
)
