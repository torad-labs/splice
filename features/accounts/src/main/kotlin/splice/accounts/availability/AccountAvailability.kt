// Aggregates the gateway's per-login availability into one row per provider.
package splice.accounts.availability

import kotlinx.serialization.json.JsonObject
import splice.core.util.LocalTimeText
import java.util.concurrent.TimeUnit

/** Single source of truth for computing live provider and account availability. */
public class AccountAvailability(private val times: LocalTimeText = LocalTimeText()) {
    private val evaluator = AccountEvaluator(times)
    private val reasons = AvailabilityReasonText(times)

    /** Evaluates the logins a `splice usage --json` command row lists, from its `/api/accounts` rows. */
    public fun evaluateHead(
        head: String,
        logins: List<JsonObject>,
        pools: JsonObject?,
        nowSeconds: Long = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
    ): ProviderAvailability {
        val poolEntries = AvailabilityJsonRead.poolAccountsByLabel(pools, head)
        val evaluated = logins.map { row ->
            val label = AvailabilityJsonRead.labelForHead(row, head)
            evaluator.evaluate(row, head, label?.let(poolEntries::get), emptyList(), nowSeconds)
        }
        return aggregateProvider(head, evaluated, emptyList(), nowSeconds)
    }

    /** The report of [providers], the gateway's providers in lineup order. */
    public fun report(providers: List<ProviderAvailability>, defaultModel: String?): AvailabilityReport {
        val availableModels = providers.filter { it.status.usable }.flatMap { it.models.readyModels }.distinct()
        val unavailable = providers.filter { it.status.knownUnavailable }.map {
            UnavailableProvider(it.provider, it.status, it.earliestResetEpochSeconds, it.reason)
        }
        return AvailabilityReport(
            version = AVAILABILITY_SCHEMA_VERSION,
            providers = providers,
            availableModels = availableModels,
            unavailableProviders = unavailable,
            defaultModel = defaultModel,
        )
    }

    internal fun aggregateProvider(
        provider: String,
        accounts: List<AccountStatusView>,
        candidateModels: List<String>,
        nowSeconds: Long,
    ): ProviderAvailability {
        val openAccounts = accounts.filter(AccountStatusView::available)
        val counts = AccountCounts(open = openAccounts.size, total = accounts.size)
        val allUnauth = accounts.isEmpty() || accounts.all { it.status == AvailabilityStatus.UNAUTHENTICATED }
        val modelAvailability = aggregateModels(accounts, openAccounts, candidateModels, nowSeconds)
        val status = resolveProviderStatus(allUnauth, openAccounts, candidateModels, modelAvailability)
        val earliestReset = computeEarliestReset(status, accounts, modelAvailability.heldModels, nowSeconds)
        val reason = reasons.providerReason(status, counts, accounts, modelAvailability.heldModels, earliestReset)
        return ProviderAvailability(provider, status, counts, modelAvailability, earliestReset, reason, accounts)
    }

    private fun aggregateModels(
        allAccounts: List<AccountStatusView>,
        openAccounts: List<AccountStatusView>,
        candidateModels: List<String>,
        nowSeconds: Long,
    ): ProviderModelAvailability {
        if (candidateModels.isNotEmpty()) {
            val ready = mutableListOf<String>()
            val held = mutableListOf<HeldModel>()
            candidateModels.forEach { candidate ->
                if (openAccounts.any { candidate in it.details.models.availableModels }) {
                    ready += candidate
                } else {
                    val reset = earliestResetForModel(allAccounts, candidate, nowSeconds)
                    held += HeldModel(candidate, reset)
                }
            }
            return ProviderModelAvailability(readyModels = ready, heldModels = held)
        }
        if (openAccounts.isEmpty()) return ProviderModelAvailability()
        val held = aggregateUnmappedHolds(openAccounts, nowSeconds)
        return ProviderModelAvailability(readyModels = emptyList(), heldModels = held)
    }

    private fun aggregateUnmappedHolds(
        openAccounts: List<AccountStatusView>,
        nowSeconds: Long,
    ): List<HeldModel> {
        val candidateNames = openAccounts.flatMap { it.details.models.heldModels.map(HeldModel::model) }.distinct()
        return candidateNames.mapNotNull { modelName ->
            val resets = openAccounts.mapNotNull { account ->
                val matching = account.details.models.heldModels.firstOrNull {
                    it.model.equals(modelName, ignoreCase = true)
                }
                if (matching == null) null else matching.resetsAtEpochSeconds to true
            }
            if (resets.size == openAccounts.size) {
                val earliest = resets.mapNotNull { it.first }.filter { it > nowSeconds }.minOrNull()
                HeldModel(modelName, earliest)
            } else {
                null
            }
        }
    }

    private fun earliestResetForModel(
        accounts: List<AccountStatusView>,
        model: String,
        nowSeconds: Long,
    ): Long? {
        val resets = accounts.filterNot { it.status == AvailabilityStatus.UNAUTHENTICATED }.mapNotNull { account ->
            val modelReset = account.details.models.heldModels
                .firstOrNull { ModelMatcher.matches(it.model, model) }
                ?.resetsAtEpochSeconds
            val reset = modelReset ?: account.earliestResetEpochSeconds
            reset?.takeIf { it > nowSeconds }
        }
        return resets.minOrNull()
    }

    private fun resolveProviderStatus(
        allUnauth: Boolean,
        openAccounts: List<AccountStatusView>,
        candidateModels: List<String>,
        models: ProviderModelAvailability,
    ): AvailabilityStatus = when {
        allUnauth -> AvailabilityStatus.UNAUTHENTICATED
        openAccounts.isEmpty() -> AvailabilityStatus.EXHAUSTED
        candidateModels.isNotEmpty() && models.readyModels.isEmpty() -> AvailabilityStatus.EXHAUSTED
        models.heldModels.isNotEmpty() -> AvailabilityStatus.PARTIAL
        else -> AvailabilityStatus.AVAILABLE
    }

    private fun computeEarliestReset(
        status: AvailabilityStatus,
        accounts: List<AccountStatusView>,
        heldModels: List<HeldModel>,
        nowSeconds: Long,
    ): Long? {
        val accountResets = accounts.mapNotNull { it.earliestResetEpochSeconds }.filter { it > nowSeconds }
        val heldResets = heldModels.mapNotNull { it.resetsAtEpochSeconds }.filter { it > nowSeconds }
        return when (status) {
            AvailabilityStatus.EXHAUSTED, AvailabilityStatus.PARTIAL -> (accountResets + heldResets).minOrNull()
            AvailabilityStatus.AVAILABLE,
            AvailabilityStatus.UNKNOWN,
            AvailabilityStatus.UNAUTHENTICATED,
            AvailabilityStatus.NOT_READY,
            AvailabilityStatus.NO_MODELS,
            -> accountResets.minOrNull()
        }
    }
}
