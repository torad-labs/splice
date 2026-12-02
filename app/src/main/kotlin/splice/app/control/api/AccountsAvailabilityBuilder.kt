// What the gateway would do with a turn now: one row per provider in its lineup, from the credentials it selects.
package splice.app.control.api

import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.GatewayAvailability
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.app.control.ConsolePorts
import splice.app.desktop.GatewayModels
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DoorCatalog
import splice.core.model.ModelTierSuffix
import java.time.Instant

internal class AccountsAvailabilityBuilder(private val ports: ConsolePorts) {
    private val availability = AccountAvailability()
    private val gatewayModels = GatewayModels()
    private val gateway = GatewayAvailability()

    /** The report as JSON, or null before the gateway has opened: there is no lineup to report yet. */
    suspend fun buildJson(): String? {
        val lane = ports.desktop?.opened?.claude ?: return null
        val lineup = lane.lineup()
        val default = if (lane.onDoor()) lane.starting(lineup).first else null
        val report = availability.report(providers(lineup), default?.let { gatewayModels.idFor(lineup, it) })
        return AccountAvailabilityJson.encodeString(report)
    }

    private suspend fun providers(lineup: DesktopLineup): List<ProviderAvailability> {
        val rows = DoorCatalog(lineup).served.flatMap { it.rows }.groupBy { it.provider }
        val now = Instant.now().epochSecond
        val signedIn = lineup.providers.map { provider ->
            val models = rows[provider.key].orEmpty().associate {
                gatewayModels.idFor(lineup, it.model) to ModelTierSuffix.strip(it.upstream)
            }
            gateway.provider(provider.key, provider.accounts(now), models, now, provider.authKind)
        }
        return signedIn + lineup.leftOut.map {
            ProviderAvailability(
                it.provider,
                AvailabilityStatus.UNAUTHENTICATED,
                AccountCounts(0, 0),
                ProviderModelAvailability(),
                null,
                it.reason,
            )
        }
    }
}
