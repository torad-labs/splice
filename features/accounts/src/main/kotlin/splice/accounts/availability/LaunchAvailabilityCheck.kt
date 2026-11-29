// Pre-launch availability check: detects when a target or default model is currently exhausted or held.
package splice.accounts.availability

import splice.core.util.LocalTimeText
import java.util.Locale

/** Checks whether a requested (or default door) model is currently exhausted/held and suggests ready alternatives. */
public class LaunchAvailabilityCheck(private val times: LocalTimeText = LocalTimeText()) {

    /** Returns a warning if [requestedModel] (or [report.defaultModel] when omitted) targets an exhausted/held model. */
    public fun check(report: AvailabilityReport, requestedModel: String?): LaunchAvailabilityWarning? {
        val target = requestedModel?.takeIf(String::isNotBlank) ?: report.defaultModel?.takeIf(String::isNotBlank)
        val alreadyReady = target != null && report.providers.any { provider ->
            provider.models.readyModels.any { it.equals(target, ignoreCase = true) }
        }
        return when {
            target == null -> checkAllExhausted(report)
            alreadyReady -> null
            else -> matchProvider(report, target)?.let { evaluateMatch(report, it, target) }
        }
    }

    private fun checkAllExhausted(report: AvailabilityReport): LaunchAvailabilityWarning? {
        if (report.providers.isEmpty() || report.providers.any { it.status.usable }) return null
        val first = report.providers.firstOrNull { it.status == AvailabilityStatus.EXHAUSTED } ?: return null
        val msg = "all configured providers are currently unavailable (${first.provider}: ${first.reason})"
        return LaunchAvailabilityWarning(msg, emptyList())
    }

    private fun matchProvider(report: AvailabilityReport, target: String): ProviderAvailability? {
        val byHeld = report.providers.firstOrNull { p ->
            p.models.heldModels.any { it.model.equals(target, ignoreCase = true) }
        }
        val byPrefix = prefixProvider(report, target)
        val byClaude = claudeProvider(report, target)
        return byHeld ?: byPrefix ?: byClaude
    }

    private fun prefixProvider(report: AvailabilityReport, target: String): ProviderAvailability? {
        if ("--" !in target) return null
        val prefix = target.substringBefore("--").lowercase(Locale.ROOT)
        val trimmed = prefix.removePrefix("claude-")
        return report.providers.firstOrNull { provider ->
            provider.head.equals(prefix, ignoreCase = true) ||
                provider.provider.equals(prefix, ignoreCase = true) ||
                provider.provider.equals(trimmed, ignoreCase = true)
        }
    }

    private fun claudeProvider(report: AvailabilityReport, target: String): ProviderAvailability? {
        val lower = target.lowercase(Locale.ROOT)
        val isClaudeModel = lower.startsWith("claude-") && "--" !in lower ||
            lower in CLAUDE_TIER_NAMES
        if (!isClaudeModel) return null
        return report.providers.firstOrNull {
            it.provider.equals("claude", ignoreCase = true) || it.head.equals("claude-splice", ignoreCase = true)
        }
    }

    private fun evaluateMatch(
        report: AvailabilityReport,
        provider: ProviderAvailability,
        target: String,
    ): LaunchAvailabilityWarning? {
        if (provider.status == AvailabilityStatus.EXHAUSTED) {
            return warning(target, provider.provider, provider.reason, report.availableModels)
        }
        if (provider.status == AvailabilityStatus.PARTIAL) {
            val held = provider.models.heldModels.firstOrNull {
                ModelMatcher.matches(it.model, target) || ModelMatcher.matches(target, it.model)
            }
            if (held != null) {
                val reset = held.resetsAtEpochSeconds?.let { "resets ${times.at(it)}" } ?: "currently held"
                return warning(target, provider.provider, "model held ($reset)", report.availableModels)
            }
        }
        return null
    }

    private fun warning(
        target: String,
        providerName: String,
        reason: String,
        availableModels: List<String>,
    ): LaunchAvailabilityWarning {
        val suggestion = when {
            availableModels.isEmpty() -> "no other models are currently available"
            availableModels.size == 1 -> "try --model ${availableModels.first()}"
            else -> {
                val listed = availableModels.take(MAX_SUGGESTED_MODELS).joinToString(", ")
                "available: $listed; try --model ${availableModels.first()}"
            }
        }
        val message = "model '$target' ($providerName) is currently exhausted: $reason; $suggestion"
        return LaunchAvailabilityWarning(message = message, availableModels = availableModels)
    }
}

private val CLAUDE_TIER_NAMES = setOf("opus", "sonnet", "haiku", "fable")

// why: cap inline launch stderr suggestions at three models so the warning stays on one readable line.
private const val MAX_SUGGESTED_MODELS = 3
