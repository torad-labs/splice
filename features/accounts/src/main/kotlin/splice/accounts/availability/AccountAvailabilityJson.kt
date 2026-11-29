// JSON wire encoding and decoding for AvailabilityReport (GET /api/accounts/availability and CLI --json).
package splice.accounts.availability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.util.JsonScalars
import splice.core.util.JsonWire

/** Encodes and decodes [AvailabilityReport] on the control-plane and CLI wire. */
public object AccountAvailabilityJson {

    public fun encode(report: AvailabilityReport): JsonObject = buildJsonObject {
        put("version", report.version)
        report.defaultModel?.let { put("default_model", it) }
        putJsonArray(AVAIL_FIELD_PROVIDERS) { report.providers.forEach { add(encodeProvider(it)) } }
        putJsonArray(AVAIL_FIELD_AVAILABLE_MODELS) { report.availableModels.forEach { add(it) } }
        putJsonArray(AVAIL_FIELD_UNAVAILABLE_PROVIDERS) {
            report.unavailableProviders.forEach { add(encodeUnavailable(it)) }
        }
    }

    public fun encodeString(report: AvailabilityReport): String = JsonWire.string(encode(report))

    public fun decode(json: String): AvailabilityReport? {
        val root = JsonScalars.objectOrNull(Json, json) ?: return null
        if (root[AVAIL_FIELD_PROVIDERS] !is JsonArray) return null
        val version = JsonScalars.int(root, "version") ?: AVAILABILITY_SCHEMA_VERSION
        val defaultModel = AvailabilityJsonRead.nonBlank(root, "default_model")
        val providers = AvailabilityJsonRead.arrayObjects(root, AVAIL_FIELD_PROVIDERS).mapNotNull(::decodeProvider)
        val availableModels = AvailabilityJsonRead.stringList(root, AVAIL_FIELD_AVAILABLE_MODELS)
        val unavailable = AvailabilityJsonRead.arrayObjects(root, AVAIL_FIELD_UNAVAILABLE_PROVIDERS)
            .mapNotNull(::decodeUnavailable)
        return AvailabilityReport(version, providers, availableModels, unavailable, defaultModel)
    }

    private fun encodeProvider(provider: ProviderAvailability): JsonObject = buildJsonObject {
        put(AVAIL_FIELD_PROVIDER, provider.provider)
        put(AVAIL_FIELD_HEAD, provider.head)
        put(AVAIL_FIELD_STATUS, provider.status.wire)
        put("open_accounts", provider.counts.open)
        put("total_accounts", provider.counts.total)
        putJsonArray(AVAIL_FIELD_READY_MODELS) { provider.models.readyModels.forEach { add(it) } }
        putJsonArray(AVAIL_FIELD_HELD_MODELS) { provider.models.heldModels.forEach { add(encodeHeld(it)) } }
        put(AVAIL_FIELD_EARLIEST_RESET, provider.earliestResetEpochSeconds)
        put(AVAIL_FIELD_REASON, provider.reason)
        putJsonArray(AVAIL_FIELD_ACCOUNTS) { provider.accounts.forEach { add(encodeAccount(it)) } }
    }

    private fun encodeAccount(account: AccountStatusView): JsonObject = buildJsonObject {
        put("label", account.label)
        put("name", account.name)
        put("kind", account.kind)
        put("plan", account.plan)
        put("available", account.available)
        put("partial", account.partial)
        put(AVAIL_FIELD_STATUS, account.status.wire)
        put("unavailable_reason", account.unavailableReason)
        putJsonArray(AVAIL_FIELD_AVAILABLE_MODELS) { account.details.models.availableModels.forEach { add(it) } }
        putJsonArray(AVAIL_FIELD_HELD_MODELS) { account.details.models.heldModels.forEach { add(encodeHeld(it)) } }
        put("five_hour_used_percent", account.details.usage.fiveHourUsedPercent)
        put("seven_day_used_percent", account.details.usage.sevenDayUsedPercent)
        put(AVAIL_FIELD_EARLIEST_RESET, account.earliestResetEpochSeconds)
    }

    private fun encodeHeld(held: HeldModel): JsonObject = buildJsonObject {
        put("model", held.model)
        put(AVAIL_FIELD_RESETS_AT, held.resetsAtEpochSeconds)
    }

    private fun encodeUnavailable(entry: UnavailableProvider): JsonObject = buildJsonObject {
        put(AVAIL_FIELD_PROVIDER, entry.provider)
        put(AVAIL_FIELD_HEAD, entry.head)
        put(AVAIL_FIELD_STATUS, entry.status.wire)
        put(AVAIL_FIELD_EARLIEST_RESET, entry.earliestResetEpochSeconds)
        put(AVAIL_FIELD_REASON, entry.reason)
    }

    private fun decodeProvider(obj: JsonObject): ProviderAvailability? {
        val provider = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_PROVIDER) ?: return null
        val head = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_HEAD) ?: provider
        val status = parseStatus(AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_STATUS)) ?: return null
        val counts = AccountCounts(
            open = JsonScalars.int(obj, "open_accounts") ?: 0,
            total = JsonScalars.int(obj, "total_accounts") ?: 0,
        )
        val models = ProviderModelAvailability(
            readyModels = AvailabilityJsonRead.stringList(obj, AVAIL_FIELD_READY_MODELS),
            heldModels = AvailabilityJsonRead.arrayObjects(obj, AVAIL_FIELD_HELD_MODELS).mapNotNull(::decodeHeld),
        )
        return ProviderAvailability(
            target = ProviderTarget(provider, head),
            status = status,
            counts = counts,
            models = models,
            earliestResetEpochSeconds = JsonScalars.long(obj, AVAIL_FIELD_EARLIEST_RESET),
            reason = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_REASON).orEmpty(),
            accounts = AvailabilityJsonRead.arrayObjects(obj, AVAIL_FIELD_ACCOUNTS).mapNotNull(::decodeAccount),
        )
    }

    private fun decodeAccount(obj: JsonObject): AccountStatusView? {
        val status = parseStatus(AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_STATUS)) ?: return null
        val usage = AccountUsageSummary(
            fiveHourUsedPercent = AvailabilityJsonRead.doubleOf(obj, "five_hour_used_percent"),
            sevenDayUsedPercent = AvailabilityJsonRead.doubleOf(obj, "seven_day_used_percent"),
        )
        val models = AccountModelAvailability(
            availableModels = AvailabilityJsonRead.stringList(obj, AVAIL_FIELD_AVAILABLE_MODELS),
            heldModels = AvailabilityJsonRead.arrayObjects(obj, AVAIL_FIELD_HELD_MODELS).mapNotNull(::decodeHeld),
        )
        val descriptor = AccountDescriptor(
            label = AvailabilityJsonRead.nonBlank(obj, "label"),
            name = AvailabilityJsonRead.nonBlank(obj, "name"),
            kind = AvailabilityJsonRead.nonBlank(obj, "kind"),
            plan = AvailabilityJsonRead.nonBlank(obj, "plan"),
        )
        return AccountStatusView(
            descriptor = descriptor,
            status = status,
            unavailableReason = AvailabilityJsonRead.nonBlank(obj, "unavailable_reason"),
            earliestResetEpochSeconds = JsonScalars.long(obj, AVAIL_FIELD_EARLIEST_RESET),
            details = AccountStatusDetails(usage = usage, models = models),
        )
    }

    private fun decodeHeld(obj: JsonObject): HeldModel? =
        AvailabilityJsonRead.nonBlank(obj, "model")?.let { HeldModel(it, JsonScalars.long(obj, AVAIL_FIELD_RESETS_AT)) }

    private fun decodeUnavailable(obj: JsonObject): UnavailableProvider? {
        val provider = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_PROVIDER) ?: return null
        val head = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_HEAD) ?: provider
        val status = parseStatus(AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_STATUS)) ?: return null
        return UnavailableProvider(
            provider = provider,
            head = head,
            status = status,
            earliestResetEpochSeconds = JsonScalars.long(obj, AVAIL_FIELD_EARLIEST_RESET),
            reason = AvailabilityJsonRead.nonBlank(obj, AVAIL_FIELD_REASON).orEmpty(),
        )
    }

    private fun parseStatus(wire: String?): AvailabilityStatus? =
        AvailabilityStatus.entries.firstOrNull { it.wire == wire }
}

private const val AVAIL_FIELD_PROVIDERS = "providers"
private const val AVAIL_FIELD_PROVIDER = "provider"
private const val AVAIL_FIELD_HEAD = "head"
private const val AVAIL_FIELD_STATUS = "status"
private const val AVAIL_FIELD_READY_MODELS = "ready_models"
private const val AVAIL_FIELD_HELD_MODELS = "held_models"
private const val AVAIL_FIELD_AVAILABLE_MODELS = "available_models"
private const val AVAIL_FIELD_UNAVAILABLE_PROVIDERS = "unavailable_providers"
private const val AVAIL_FIELD_EARLIEST_RESET = "earliest_reset_epoch_seconds"
private const val AVAIL_FIELD_RESETS_AT = "resets_at_epoch_seconds"
private const val AVAIL_FIELD_REASON = "reason"
private const val AVAIL_FIELD_ACCOUNTS = "accounts"
