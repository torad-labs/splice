// Best-effort live provider availability bridge for `splice sessions` and `splice sessions --json`.
package splice.app.cli

import kotlinx.serialization.json.JsonObject
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilitySummaryText
import splice.app.cli.accounts.DaemonAvailabilitySource
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText
import splice.sessions.list.SessionProviderAvailability

internal class DaemonSessionAvailability(
    private val times: LocalTimeText = LocalTimeText(),
) : SessionProviderAvailability {
    override fun summaryLine(envReader: EnvReader): String? =
        DaemonAvailabilitySource(envReader).read()?.let { AvailabilitySummaryText(times).footerLine(it) }

    fun availabilityJson(envReader: EnvReader): JsonObject? =
        DaemonAvailabilitySource(envReader).read()?.let(AccountAvailabilityJson::encode)
}
