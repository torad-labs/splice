// Best-effort live provider availability bridge for `splice sessions` and `splice sessions --json`.
package splice.app.cli

import kotlinx.serialization.json.JsonObject
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilitySummaryText
import splice.accounts.command.DaemonAvailabilitySource
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText
import splice.sessions.list.SessionProviderAvailability

internal class DaemonSessionAvailability(
    private val errors: TerminalOutput,
    private val times: LocalTimeText = LocalTimeText(),
) : SessionProviderAvailability {
    override fun summaryLine(envReader: EnvReader): String? =
        DaemonAvailabilitySource(envReader, errors).read()?.let { AvailabilitySummaryText(times).footerLine(it) }

    fun availabilityJson(envReader: EnvReader): JsonObject? =
        DaemonAvailabilitySource(envReader, errors).read()?.let(AccountAvailabilityJson::encode)
}
