// A gateway account's status comes from the pool that selects it; a full meter is not a refusal.
package splice.accounts.availability

import splice.accounts.pool.GatewayRoster
import splice.accounts.pool.HeadAccountCredential
import splice.accounts.pool.HeadAccountView
import splice.accounts.pool.HeadAccountWindow
import splice.accounts.pool.HeldWords
import splice.core.failure.OwnerStep
import splice.core.usage.QuotaFreshness

public class GatewayAvailability {
    private val aggregate = AccountAvailability()
    private val words = HeldWords()

    /** [models] maps the public picker IDs to the actual upstream IDs that account selection checks. */
    public fun provider(
        key: String,
        roster: GatewayRoster?,
        models: Map<String, String>,
        nowSeconds: Long,
        authKind: String?,
    ): ProviderAvailability {
        if (roster == null) {
            return ProviderAvailability(
                key,
                AvailabilityStatus.UNKNOWN,
                AccountCounts(null, null),
                ProviderModelAvailability(),
                null,
                "gateway account standing unknown",
            )
        }
        val pool = roster.pool
        val logins = pool.accounts.map { account ->
            val fields = roster.descriptions[account.label]?.fields
            val descriptor = AccountDescriptor(account.label, fields?.get("display_name"), authKind, account.plan)
            login(account, pool.blockedUntilEpochSecondsByLabel[account.label], models, nowSeconds, descriptor)
        }
        return aggregate.aggregateProvider(key, logins, models.keys.toList(), nowSeconds)
    }

    private fun login(
        account: HeadAccountView,
        deadline: Long?,
        models: Map<String, String>,
        nowSeconds: Long,
        descriptor: AccountDescriptor,
    ): AccountStatusView {
        val authReason = authReason(account.credential)
        val quota = account.quota
        val blocked = !account.available || authReason != null
        val holds = quota.holds.models.associateBy { it.model }
        val held = models.mapNotNull { (id, upstream) ->
            if (blocked) HeldModel(id, deadline) else holds[upstream]?.let { HeldModel(id, it.resetEpochSeconds) }
        }
        val ready = if (blocked) emptyList() else models.filterValues { it !in holds }.keys.toList()
        val availability = AccountModelAvailability(ready, held)
        val status = if (account.credential.ownerBlock?.step == OwnerStep.ADD_CREDIT) {
            AvailabilityStatus.EXHAUSTED
        } else {
            status(authReason, blocked, availability)
        }
        val usage = AccountUsageSummary(
            current(quota.fiveHour, quota.observedAtEpochSeconds, nowSeconds),
            current(quota.sevenDay, quota.observedAtEpochSeconds, nowSeconds),
        )
        return AccountStatusView(
            descriptor,
            status,
            authReason ?: "provider limit".takeIf { status == AvailabilityStatus.EXHAUSTED },
            deadline ?: held.mapNotNull(HeldModel::resetsAtEpochSeconds).minOrNull(),
            AccountStatusDetails(usage, availability),
        )
    }

    private fun authReason(auth: HeadAccountCredential): String? = when {
        auth.ownerBlock != null -> words.blocked(auth.ownerBlock)
        auth.renewable -> "token expired"
        !auth.present -> "not signed in"
        else -> auth.exclusionReason
    }

    private fun status(auth: String?, blocked: Boolean, models: AccountModelAvailability): AvailabilityStatus = when {
        auth != null -> AvailabilityStatus.UNAUTHENTICATED
        blocked -> AvailabilityStatus.EXHAUSTED
        models.availableModels.isEmpty() && models.heldModels.isNotEmpty() -> AvailabilityStatus.EXHAUSTED
        models.heldModels.isNotEmpty() -> AvailabilityStatus.PARTIAL
        else -> AvailabilityStatus.AVAILABLE
    }

    private fun current(window: HeadAccountWindow, observed: Long?, now: Long): Double? =
        window.usedPercent.takeIf { QuotaFreshness.current(observed, window.resetEpochSeconds, now) }
}
