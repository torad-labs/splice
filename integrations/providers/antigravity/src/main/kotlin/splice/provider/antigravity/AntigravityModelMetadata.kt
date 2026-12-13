package splice.provider.antigravity

/** Display facts for models missing them on the wire.
 *  Antigravity ACP uses the provider key, not a public HTTP endpoint */
public object AntigravityModelMetadata {
    public fun description(contextWindow: Long, levels: List<String>): String {
        val window = when {
            contextWindow >= ONE_MILLION_WINDOW -> "1M context window"
            contextWindow >= ONE_THOUSAND_WINDOW -> "${contextWindow / ONE_THOUSAND_WINDOW}K context window"
            else -> null
        }
        val effort = "adjustable reasoning effort".takeIf { levels.isNotEmpty() }
        val traits = listOfNotNull(window, effort).joinToString(" and ")
        return if (traits.isEmpty()) "Antigravity model." else "Antigravity model with $traits."
    }
}

// Window labels use decimal token units: a million tokens displays as 1M.
private const val ONE_MILLION_WINDOW = 1_000_000L

// Smaller windows show whole thousands of tokens, not binary kilobytes.
private const val ONE_THOUSAND_WINDOW = 1_000L
