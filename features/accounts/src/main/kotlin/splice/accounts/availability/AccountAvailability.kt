// Computes live per-account and per-provider/head availability from /api/accounts and live model catalogs.
package splice.accounts.availability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import java.util.concurrent.TimeUnit

/** Single source of truth for computing live provider and account availability. */
public class AccountAvailability(private val times: LocalTimeText = LocalTimeText()) {
    private val evaluator = AccountEvaluator(times)
    private val reasons = AvailabilityReasonText(times)

    /** Computes an [AvailabilityReport] from a `GET /api/accounts` JSON body, or null if [accountsJson] is invalid. */
    public fun fromAccountsJson(
        accountsJson: String,
        context: AvailabilityContext = AvailabilityContext(),
        nowSeconds: Long = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
    ): AvailabilityReport? {
        val root = JsonScalars.objectOrNull(Json, accountsJson) ?: return null
        if (root["accounts"] == null) return null
        val rows = AvailabilityJsonRead.arrayObjects(root, "accounts")
        val pools = root["head_pools"] as? JsonObject
        return fromParsed(rows, pools, context, nowSeconds)
    }

    /** Evaluates a single head's account rows (also used by `splice usage --json` for consistent counts/statuses). */
    public fun evaluateHead(
        target: ProviderTarget,
        logins: List<JsonObject>,
        pools: JsonObject?,
        context: AvailabilityContext = AvailabilityContext(),
        nowSeconds: Long = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
    ): ProviderAvailability {
        val models = resolveModels(target, context)
        val poolEntries = AvailabilityJsonRead.poolAccountsByLabel(pools, target.head)
        val evaluated = logins.map { row ->
            val label = AvailabilityJsonRead.labelForHead(row, target.head)
            evaluator.evaluate(row, target.head, label?.let(poolEntries::get), models, nowSeconds)
        }
        val offline = target.head in context.offlineHeads && target.provider !in context.doorProviders
        return aggregateProvider(target, evaluated, models, offline, nowSeconds)
    }

    private fun fromParsed(
        rows: List<JsonObject>,
        pools: JsonObject?,
        context: AvailabilityContext,
        nowSeconds: Long,
    ): AvailabilityReport {
        val orderedHeads = collectHeads(rows, context)
        val providers = mutableListOf<ProviderAvailability>()
        val coveredKeys = LinkedHashSet<String>()
        orderedHeads.forEach { head ->
            val logins = rows.filter { head in AvailabilityJsonRead.stringList(it, "heads") }
            val provider = resolveProviderName(head, logins, context)
            if (logins.isNotEmpty() || head in context.offlineHeads) {
                providers += evaluateHead(ProviderTarget(provider, head), logins, pools, context, nowSeconds)
                coveredKeys += head
                coveredKeys += provider
            }
        }
        appendDoorOnlyProviders(providers, coveredKeys, context)
        appendUnauthenticatedProviders(providers, coveredKeys, context)
        val availableModels = providers.filter { it.status.usable }.flatMap { it.models.readyModels }.distinct()
        val unavailable = providers.filterNot { it.status.usable }.map {
            UnavailableProvider(it.provider, it.head, it.status, it.earliestResetEpochSeconds, it.reason)
        }
        return AvailabilityReport(
            version = AVAILABILITY_SCHEMA_VERSION,
            providers = providers,
            availableModels = availableModels,
            unavailableProviders = unavailable,
            defaultModel = context.defaultModel,
        )
    }

    private fun collectHeads(rows: List<JsonObject>, context: AvailabilityContext): List<String> {
        val ordered = LinkedHashSet<String>()
        ordered += context.providersByHead.keys
        ordered += context.modelsByHead.keys
        rows.forEach { row -> ordered += AvailabilityJsonRead.stringList(row, "heads") }
        ordered += context.offlineHeads
        return ordered.toList()
    }

    private fun resolveProviderName(head: String, logins: List<JsonObject>, context: AvailabilityContext): String =
        context.providersByHead[head]
            ?: logins.firstNotNullOfOrNull { AvailabilityJsonRead.nonBlank(it, "provider") }
            ?: head

    private fun resolveModels(target: ProviderTarget, context: AvailabilityContext): List<String> =
        context.doorProviders[target.provider]?.takeIf { it.isNotEmpty() }
            ?: context.modelsByHead[target.head]?.takeIf { it.isNotEmpty() }
            ?: context.modelsByHead[target.provider].orEmpty()

    private fun appendDoorOnlyProviders(
        providers: MutableList<ProviderAvailability>,
        coveredKeys: MutableSet<String>,
        context: AvailabilityContext,
    ) {
        context.doorProviders.forEach { (providerKey, models) ->
            if (providerKey !in coveredKeys) {
                providers += ProviderAvailability(
                    target = ProviderTarget(providerKey, providerKey),
                    status = AvailabilityStatus.AVAILABLE,
                    counts = AccountCounts(open = 1, total = 1),
                    models = ProviderModelAvailability(readyModels = models, heldModels = emptyList()),
                    earliestResetEpochSeconds = null,
                    reason = "ready on door",
                    accounts = emptyList(),
                )
                coveredKeys += providerKey
            }
        }
    }

    private fun appendUnauthenticatedProviders(
        providers: MutableList<ProviderAvailability>,
        coveredKeys: MutableSet<String>,
        context: AvailabilityContext,
    ) {
        context.unauthenticatedProviders.forEach { (providerKey, why) ->
            if (providerKey !in coveredKeys) {
                providers += ProviderAvailability(
                    target = ProviderTarget(providerKey, providerKey),
                    status = AvailabilityStatus.UNAUTHENTICATED,
                    counts = AccountCounts(open = 0, total = 0),
                    models = ProviderModelAvailability(),
                    earliestResetEpochSeconds = null,
                    reason = why.ifBlank { "not signed in" },
                    accounts = emptyList(),
                )
                coveredKeys += providerKey
            }
        }
    }

    private fun aggregateProvider(
        target: ProviderTarget,
        accounts: List<AccountStatusView>,
        candidateModels: List<String>,
        offline: Boolean,
        nowSeconds: Long,
    ): ProviderAvailability {
        if (offline) {
            val counts = AccountCounts(open = 0, total = accounts.size)
            val reason = reasons.providerReason(AvailabilityStatus.OFFLINE, counts, accounts, emptyList(), null)
            return ProviderAvailability(
                target = target,
                status = AvailabilityStatus.OFFLINE,
                counts = counts,
                models = ProviderModelAvailability(),
                earliestResetEpochSeconds = null,
                reason = reason,
                accounts = accounts,
            )
        }
        val openAccounts = accounts.filter(AccountStatusView::available)
        val counts = AccountCounts(open = openAccounts.size, total = accounts.size)
        val allUnauth = accounts.isEmpty() || accounts.all { it.status == AvailabilityStatus.UNAUTHENTICATED }
        val modelAvailability = aggregateModels(accounts, openAccounts, candidateModels, nowSeconds)
        val status = resolveProviderStatus(allUnauth, openAccounts, candidateModels, modelAvailability)
        val earliestReset = computeEarliestReset(status, accounts, modelAvailability.heldModels, nowSeconds)
        val reason = reasons.providerReason(status, counts, accounts, modelAvailability.heldModels, earliestReset)
        return ProviderAvailability(target, status, counts, modelAvailability, earliestReset, reason, accounts)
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
            AvailabilityStatus.OFFLINE,
            AvailabilityStatus.UNAUTHENTICATED,
            -> accountResets.minOrNull()
        }
    }
}
