package splice.core.topology

import kotlinx.serialization.Serializable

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

internal const val MAX_OTLP_LANE_VALUES = 32
internal const val MAX_OTLP_LANE_VALUE_LENGTH = 64

private val valueShape = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,${MAX_OTLP_LANE_VALUE_LENGTH - 1}}")
private val credentialShape = Regex(
    "(?:^|[./_-])(?:spk_|sk[-_]|rk[-_]|gh[pousr]_|github_pat_|glpat[-_]|xox[baprs]-|" +
        "eyJ[A-Za-z0-9_-]+\\.|(?:AKIA|ASIA)[A-Z0-9]{16})",
    RegexOption.IGNORE_CASE,
)
