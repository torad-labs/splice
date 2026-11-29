// Assembles live provider and model availability context on the daemon for GET /api/accounts/availability.
package splice.app.control.api

import splice.accounts.availability.AccountAvailability
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityContext
import splice.accounts.availability.AvailabilityReport
import splice.app.control.ConsolePorts
import splice.app.control.ManagedHead
import splice.app.desktop.GatewayModels

/** Builds the live JSON response of `GET /api/accounts/availability` from in-process head, account, and door state. */
internal class AccountsAvailabilityBuilder(
    private val heads: Map<String, ManagedHead>,
    private val ports: ConsolePorts,
) {
    private val availability = AccountAvailability()
    private val gatewayModels = GatewayModels()

    suspend fun buildJson(accountsJson: String): String {
        val context = readContext()
        val report = availability.fromAccountsJson(accountsJson, context) ?: emptyReport(context.defaultModel)
        return AccountAvailabilityJson.encodeString(report)
    }

    private suspend fun readContext(): AvailabilityContext {
        val declared = ports.declaredHeads?.invoke().orEmpty()
        val providersByHead = declared.mapValues { it.value.provider }
        val offlineHeads = heads.filterValues { !it.head.healthSnapshot().running }.keys
        val modelsByHead = heads.mapValues { (_, managed) ->
            managed.statusline.catalog?.live()?.discoveryRows().orEmpty().map { it.id }
        }.filterValues { it.isNotEmpty() }
        val opened = ports.desktop?.opened
        if (opened == null) {
            return AvailabilityContext(
                modelsByHead = modelsByHead,
                offlineHeads = offlineHeads,
                providersByHead = providersByHead,
            )
        }
        val lineup = opened.claude.lineup()
        val doorProviders = lineup.picker.groupBy { it.provider }.mapValues { (_, models) ->
            models.map { gatewayModels.idFor(lineup, it.model) }.distinct()
        }
        val unauthProviders = lineup.leftOut.associate { it.provider to it.reason }
        val defaultModel = if (opened.claude.onDoor()) {
            opened.claude.starting(lineup).first?.let { gatewayModels.idFor(lineup, it) }
        } else {
            null
        }
        return AvailabilityContext(
            modelsByHead = modelsByHead,
            offlineHeads = offlineHeads,
            providersByHead = providersByHead,
            doorProviders = doorProviders,
            unauthenticatedProviders = unauthProviders,
            defaultModel = defaultModel,
        )
    }

    private fun emptyReport(defaultModel: String?): AvailabilityReport = AvailabilityReport(
        providers = emptyList(),
        availableModels = emptyList(),
        unavailableProviders = emptyList(),
        defaultModel = defaultModel,
    )
}
