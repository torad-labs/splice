// The gateway selects models on provider runtimes; only a daemon without the gateway uses the head roster.
package splice.app.control.api

import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityContext
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.GatewayAvailability
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.ProviderTarget
import splice.app.control.AccountRoster
import splice.app.control.ConsolePorts
import splice.app.control.ManagedHead
import splice.app.desktop.GatewayModels
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DoorCatalog
import splice.core.model.ModelTierSuffix
import java.time.Instant

internal class AccountsAvailabilityBuilder(
    private val heads: Map<String, ManagedHead>,
    private val ports: ConsolePorts,
) {
    private val availability = AccountAvailability()
    private val gatewayModels = GatewayModels()
    private val gateway = GatewayAvailability()

    suspend fun buildJson(roster: AccountRoster): String {
        val lane = ports.desktop?.opened?.claude
        val report = if (lane != null) {
            val lineup = lane.lineup()
            val default = if (lane.onDoor()) lane.starting(lineup).first else null
            availability.report(providers(lineup), default?.let { gatewayModels.idFor(lineup, it) })
        } else {
            availability.fromAccountsJson(roster.json(), headContext()) ?: availability.report(emptyList(), null)
        }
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
                ProviderTarget(it.provider),
                AvailabilityStatus.UNAUTHENTICATED,
                AccountCounts(0, 0),
                ProviderModelAvailability(),
                null,
                it.reason,
            )
        }
    }

    private fun headContext(): AvailabilityContext {
        val declared = ports.declaredHeads?.invoke().orEmpty()
        val offlineHeads = heads.filterValues { !it.head.healthSnapshot().running }.keys
        val modelsByHead = heads.mapValues { (_, managed) ->
            managed.statusline.catalog?.live()?.discoveryRows().orEmpty().map { it.id }
        }.filterValues { it.isNotEmpty() }
        return AvailabilityContext(
            modelsByHead = modelsByHead,
            offlineHeads = offlineHeads,
            providersByHead = declared.mapValues { it.value.provider },
        )
    }
}
