// What the gateway would do with a turn now: one row per provider in its lineup, from the credentials it selects.
package splice.app.control.api

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.GatewayAvailability
import splice.accounts.availability.ModelRoster
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.RuntimeHealth
import splice.accounts.availability.ServedModels
import splice.app.control.GatewayPorts
import splice.app.desktop.GatewayModels
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DoorCatalog
import splice.core.model.ModelTierSuffix
import splice.models.catalog.ModelServeMode
import splice.upstream.codemode.ProcessDispatchers
import java.time.Instant

internal class AccountsAvailabilityBuilder(
    private val ports: GatewayPorts,
    private val runtimes: LocalRuntimeHealth = LocalRuntimeHealth(),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
) {
    private val availability = AccountAvailability()
    private val gatewayModels = GatewayModels()
    private val gateway = GatewayAvailability()
    private val health = RuntimeHealth()
    private val servedModels = ServedModels()

    /** The report as JSON, or null before the gateway has opened: there is no lineup to report yet. */
    suspend fun buildJson(): String? {
        val lane = ports.desktop?.opened?.claude ?: return null
        val lineup = lane.lineup()
        val default = if (lane.onDoor()) lane.starting(lineup).first else null
        val report = availability.report(providers(lineup), default?.let { gatewayModels.idFor(lineup, it) })
        return AccountAvailabilityJson.encodeString(report)
    }

    private suspend fun providers(lineup: DesktopLineup): List<ProviderAvailability> {
        val catalog = DoorCatalog(lineup)
        val rows = catalog.served.flatMap { it.rows }.groupBy { it.provider }
        val now = Instant.now().epochSecond
        // A local runtime's own word comes last: a login open on a runtime that would not serve reads as not ready.
        val urls = lineup.providers.mapNotNull { provider -> provider.localRuntimeUrl?.let { provider.key to it } }
        val readings = runInterruptible(io) { runtimes.read(urls.toMap()) }
        val signedIn = lineup.providers.map { provider ->
            val models = rows[provider.key].orEmpty().associate {
                gatewayModels.idFor(lineup, it.model) to ModelTierSuffix.strip(it.upstream)
            }
            val standing = gateway.provider(provider.key, provider.accounts(now), models, now, provider.authKind)
            // A login open on a provider that serves no model reaches nothing: its row says why, before the runtime.
            val picker = catalog.gateway.byProvider[provider.key]
            val roster = ModelRoster(
                listed = picker?.models?.size ?: 0,
                setToNone = picker?.selection?.policy?.effectiveMode == ModelServeMode.NONE,
            )
            health.apply(servedModels.apply(standing, roster), readings[provider.key])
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
