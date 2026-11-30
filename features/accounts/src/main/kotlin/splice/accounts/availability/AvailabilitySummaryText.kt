// Text formatting for `splice accounts` tables and concise `Providers:` footers in session listings.
package splice.accounts.availability

import splice.core.util.LocalTimeText

/** Renders human- and agent-scannable availability tables and single-line footers. */
public class AvailabilitySummaryText(private val times: LocalTimeText = LocalTimeText()) {

    /** Crisp aligned table for `splice accounts [--available]`. */
    public fun tableLines(report: AvailabilityReport, availableOnly: Boolean = false): List<String> {
        val shown = if (availableOnly) report.filterAvailable() else report
        if (shown.providers.isEmpty()) return listOf(emptyMessage(report, availableOnly))
        val rows = shown.providers.map(::rowCells)
        val widths = HEADERS.mapIndexed { col, header ->
            maxOf(header.length, rows.maxOf { it[col].length })
        }
        val headerLine = HEADERS.mapIndexed { col, header ->
            if (col == HEADERS.lastIndex) header else header.padEnd(widths[col])
        }.joinToString(COLUMN_GAP)
        val bodyLines = rows.map { cells ->
            cells.mapIndexed { col, cell ->
                if (col == cells.lastIndex) cell else cell.padEnd(widths[col])
            }.joinToString(COLUMN_GAP)
        }
        return listOf(headerLine) + bodyLines
    }

    /** Concise single-line `Providers:` footer for `splice session list` and `splice sessions`, or null when empty. */
    public fun footerLine(report: AvailabilityReport): String? {
        if (report.providers.isEmpty()) return null
        val available = report.providers.filter { it.status.usable }.map(::availableChip)
        val exhausted = report.providers.filter { it.status == AvailabilityStatus.EXHAUSTED }.map(::unavailableChip)
        val otherDown = report.providers.filter {
            it.status == AvailabilityStatus.OFFLINE || it.status == AvailabilityStatus.UNAUTHENTICATED
        }.map(::unavailableChip)
        val unknown = report.providers.filter { it.status == AvailabilityStatus.UNKNOWN }.map { it.provider }
        val sections = buildList {
            if (available.isNotEmpty()) add("available: ${available.joinToString(", ")}")
            if (exhausted.isNotEmpty()) add("exhausted: ${exhausted.joinToString(", ")}")
            if (unknown.isNotEmpty()) add("unknown: ${unknown.joinToString(", ")}")
            if (otherDown.isNotEmpty()) add("unavailable: ${otherDown.joinToString(", ")}")
        }
        return sections.takeIf { it.isNotEmpty() }?.joinToString(" | ")?.let { "Providers: $it" }
    }

    private fun emptyMessage(fullReport: AvailabilityReport, availableOnly: Boolean): String {
        if (!availableOnly) return "no logged-in providers configured (run 'splice setup' or 'splice console')"
        val earliest = fullReport.unavailableProviders.mapNotNull { it.earliestResetEpochSeconds }.minOrNull()
        return earliest?.let { "no providers currently available (earliest reset: ${times.at(it)})" }
            ?: "no providers currently available"
    }

    private fun rowCells(provider: ProviderAvailability): List<String> {
        val name = if (provider.head != provider.provider && provider.provider.isNotBlank()) {
            "${provider.provider} (${provider.head})"
        } else {
            provider.provider
        }
        val counts = provider.counts
        val accounts = if (counts.total == null) "unknown" else "${counts.open}/${counts.total}"
        val models = formatModels(provider.models.readyModels)
        return listOf(name, provider.status.label, accounts, models, provider.reason)
    }

    private fun formatModels(models: List<String>): String {
        if (models.isEmpty()) return "-"
        val head = models.take(MAX_TABLE_MODELS).joinToString(", ")
        val rest = models.size - MAX_TABLE_MODELS
        return if (rest > 0) "$head (+$rest more)" else head
    }

    private fun availableChip(provider: ProviderAvailability): String {
        val tag = if (provider.status == AvailabilityStatus.PARTIAL) " [partial]" else ""
        val firstModel = provider.models.readyModels.firstOrNull()
        val sample = firstModel?.let { " ($it)" }.orEmpty()
        return "${provider.provider}$tag$sample"
    }

    private fun unavailableChip(provider: ProviderAvailability): String {
        val reset = provider.earliestResetEpochSeconds?.let { " (resets ${times.at(it)})" }.orEmpty()
        return "${provider.provider}$reset"
    }
}

private val HEADERS = listOf("PROVIDER", "STATUS", "ACCOUNTS", "READY MODELS", "NOTE")
private const val COLUMN_GAP = "  "

// why: show up to three concrete model selectors in the table cell before summarizing extras as "(+N more)".
private const val MAX_TABLE_MODELS = 3
