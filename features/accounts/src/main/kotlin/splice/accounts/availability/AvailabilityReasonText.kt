// Concise human- and agent-readable availability sentences (zero em-dashes).
package splice.accounts.availability

import splice.core.util.LocalTimeText
import kotlin.math.roundToInt

/** Builds concise, deterministic reason strings for providers and accounts. */
internal class AvailabilityReasonText(private val times: LocalTimeText = LocalTimeText()) {

    fun providerReason(
        status: AvailabilityStatus,
        counts: AccountCounts,
        accounts: List<AccountStatusView>,
        heldModels: List<HeldModel>,
        earliestReset: Long?,
    ): String = when (status) {
        AvailabilityStatus.UNKNOWN -> "gateway account standing unknown"
        AvailabilityStatus.UNAUTHENTICATED -> unauthenticatedReason(counts, accounts)
        AvailabilityStatus.NOT_READY -> "runtime not ready"
        AvailabilityStatus.NO_MODELS -> "serves no model"
        AvailabilityStatus.EXHAUSTED -> exhaustedReason(counts, accounts, earliestReset)
        AvailabilityStatus.PARTIAL -> partialReason(counts, accounts, heldModels)
        AvailabilityStatus.AVAILABLE -> availableReason(counts, accounts)
    }

    fun windowExhaustedReason(fiveFull: Boolean, sevenFull: Boolean, resetEpochSeconds: Long?): String {
        val label = when {
            fiveFull && sevenFull -> "5h and 7d at 100%"
            sevenFull -> "7d at 100%"
            else -> "5h at 100%"
        }
        return resetEpochSeconds?.let { "$label, resets ${times.at(it)}" } ?: label
    }

    fun allModelsHeldReason(earliestReset: Long?): String =
        earliestReset?.let { "all models held until ${times.at(it)}" } ?: "all models held"

    fun resetSuffix(resetEpochSeconds: Long?): String =
        resetEpochSeconds?.let { "resets ${times.at(it)}" } ?: ""

    private fun unauthenticatedReason(counts: AccountCounts, accounts: List<AccountStatusView>): String {
        val base = loginCounts(counts)
        val detail = accounts.firstNotNullOfOrNull { it.unavailableReason } ?: "not signed in"
        return if (counts.total == 0) detail else "$base · $detail"
    }

    private fun exhaustedReason(
        counts: AccountCounts,
        accounts: List<AccountStatusView>,
        earliestReset: Long?,
    ): String {
        val base = loginCounts(counts)
        val exhausted = accounts.filter { it.status == AvailabilityStatus.EXHAUSTED }
        val detail = exhaustedDetail(exhausted, earliestReset)
        return "$base · $detail"
    }

    private fun exhaustedDetail(exhausted: List<AccountStatusView>, earliestReset: Long?): String {
        val firstReason = exhausted.firstNotNullOfOrNull { it.unavailableReason }
        val resetNote = earliestReset?.let { "resets ${times.at(it)}" }
        return when {
            firstReason != null && (resetNote == null || "resets " in firstReason || "until " in firstReason) ->
                firstReason
            firstReason != null -> "$firstReason, $resetNote"
            resetNote != null -> "quota exhausted, $resetNote"
            else -> "quota exhausted"
        }
    }

    private fun partialReason(
        counts: AccountCounts,
        accounts: List<AccountStatusView>,
        heldModels: List<HeldModel>,
    ): String {
        val base = availableReason(counts, accounts)
        if (heldModels.isEmpty()) return base
        val heldSummary = heldModels.take(MAX_HELD_IN_REASON).joinToString(", ") { held ->
            held.resetsAtEpochSeconds?.let { "${held.model} until ${times.at(it)}" } ?: held.model
        }
        val extra = (heldModels.size - MAX_HELD_IN_REASON).takeIf { it > 0 }?.let { " (+$it more)" }.orEmpty()
        return "$base · held: $heldSummary$extra"
    }

    private fun availableReason(counts: AccountCounts, accounts: List<AccountStatusView>): String {
        val base = loginCounts(counts)
        val lead = accounts.firstOrNull { it.available } ?: return base
        val summary = leadSummary(lead) ?: return base
        return "$base ($summary)"
    }

    private fun leadSummary(account: AccountStatusView): String? {
        val who = account.name?.takeIf(String::isNotBlank) ?: account.label?.takeIf(String::isNotBlank)
        val usage = account.details.usage
        val pct = listOfNotNull(
            usage.fiveHourUsedPercent?.let { "5h ${it.roundToInt()}%" },
            usage.sevenDayUsedPercent?.let { "7d ${it.roundToInt()}%" },
        ).joinToString(", ")
        return listOfNotNull(who, pct.takeIf(String::isNotEmpty)).joinToString(", ").takeIf(String::isNotEmpty)
    }

    private fun loginCounts(counts: AccountCounts): String {
        val noun = if (counts.total == 1) "login" else "logins"
        return "${counts.open} of ${counts.total} $noun open"
    }
}

// why: show at most two held model names inline before collapsing the remainder into "(+N more)" for scannability.
private const val MAX_HELD_IN_REASON = 2
