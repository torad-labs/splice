// Live availability models for logged-in providers, accounts, and selectable models.
package splice.accounts.availability

/** Availability status of a provider/head or individual account right now. */
public enum class AvailabilityStatus(public val wire: String, public val label: String) {
    AVAILABLE("available", "AVAILABLE"),
    PARTIAL("partial", "PARTIAL"),
    EXHAUSTED("exhausted", "EXHAUSTED"),
    OFFLINE("offline", "OFFLINE"),
    UNAUTHENTICATED("unauthenticated", "UNAUTHENTICATED"),
    ;

    public val usable: Boolean get() = this == AVAILABLE || this == PARTIAL
}

/** Identifies a provider and its head key together. */
public data class ProviderTarget(
    val provider: String,
    val head: String = provider,
)

/** One model or model family currently held/exhausted and when it is expected to reopen. */
public data class HeldModel(
    val model: String,
    val resetsAtEpochSeconds: Long? = null,
)

/** Current 5h/7d usage readings reported for an account, null when absent or not current. */
public data class AccountUsageSummary(
    val fiveHourUsedPercent: Double? = null,
    val sevenDayUsedPercent: Double? = null,
)

/** Model-level availability for a single account. */
public data class AccountModelAvailability(
    val availableModels: List<String> = emptyList(),
    val heldModels: List<HeldModel> = emptyList(),
)

/** Identifying fields of an account row, grouped to keep constructor widths small. */
public data class AccountDescriptor(
    val label: String?,
    val name: String?,
    val kind: String?,
    val plan: String?,
)

/** Secondary facts for an evaluated account, grouped to keep constructor width small. */
public data class AccountStatusDetails(
    val usage: AccountUsageSummary = AccountUsageSummary(),
    val models: AccountModelAvailability = AccountModelAvailability(),
)

/** Evaluated live availability of a single account row. */
public data class AccountStatusView(
    val descriptor: AccountDescriptor,
    val status: AvailabilityStatus,
    val unavailableReason: String?,
    val earliestResetEpochSeconds: Long?,
    val details: AccountStatusDetails = AccountStatusDetails(),
) {
    public val label: String? get() = descriptor.label
    public val name: String? get() = descriptor.name
    public val kind: String? get() = descriptor.kind
    public val plan: String? get() = descriptor.plan
    public val available: Boolean get() = status.usable
    public val partial: Boolean get() = status == AvailabilityStatus.PARTIAL
}

/** Open vs total account counts for a provider/head. */
public data class AccountCounts(
    val open: Int,
    val total: Int,
)

/** Model-level availability aggregated across all accounts of a provider/head. */
public data class ProviderModelAvailability(
    val readyModels: List<String> = emptyList(),
    val heldModels: List<HeldModel> = emptyList(),
)

/** Live availability summary for one provider/head. */
public data class ProviderAvailability(
    val target: ProviderTarget,
    val status: AvailabilityStatus,
    val counts: AccountCounts,
    val models: ProviderModelAvailability,
    val earliestResetEpochSeconds: Long?,
    val reason: String,
    val accounts: List<AccountStatusView> = emptyList(),
) {
    public val provider: String get() = target.provider
    public val head: String get() = target.head
}

/** Concise entry in the top-level unavailable_providers list. */
public data class UnavailableProvider(
    val provider: String,
    val head: String,
    val status: AvailabilityStatus,
    val earliestResetEpochSeconds: Long?,
    val reason: String,
)

/** Top-level payload of GET /api/accounts/availability and `splice accounts --json`. */
public data class AvailabilityReport(
    val version: Int = 1,
    val providers: List<ProviderAvailability>,
    val availableModels: List<String>,
    val unavailableProviders: List<UnavailableProvider>,
    val defaultModel: String? = null,
) {
    /** Filters strictly to providers and accounts that can serve right now. */
    public fun filterAvailable(): AvailabilityReport {
        val ready = providers.filter { it.status.usable }.map { provider ->
            provider.copy(accounts = provider.accounts.filter(AccountStatusView::available))
        }
        return AvailabilityReport(
            version = version,
            providers = ready,
            availableModels = ready.flatMap { it.models.readyModels }.distinct(),
            unavailableProviders = emptyList(),
            defaultModel = defaultModel,
        )
    }
}

/** Additional daemon/catalog context folded into live availability computation. */
public data class AvailabilityContext(
    val modelsByHead: Map<String, List<String>> = emptyMap(),
    val offlineHeads: Set<String> = emptySet(),
    val providersByHead: Map<String, String> = emptyMap(),
    val doorProviders: Map<String, List<String>> = emptyMap(),
    val unauthenticatedProviders: Map<String, String> = emptyMap(),
    val defaultModel: String? = null,
)

/** Pre-launch warning when the target model/provider is currently exhausted or held. */
public data class LaunchAvailabilityWarning(
    val message: String,
    val availableModels: List<String>,
)

// why: version 1 is the initial wire schema of GET /api/accounts/availability and `splice accounts --json`.
internal const val AVAILABILITY_SCHEMA_VERSION: Int = 1
