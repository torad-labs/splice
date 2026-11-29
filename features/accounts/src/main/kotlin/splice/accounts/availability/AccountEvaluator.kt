// Per-account live availability evaluation and model-family matching.
package splice.accounts.availability

import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Matches held model family names (e.g. "Fable", "sonnet") or upstream IDs against concrete model selectors. */
internal object ModelMatcher {
    fun matches(heldName: String, candidateModel: String): Boolean {
        val held = heldName.trim()
        val candidate = candidateModel.trim()
        val upstream = candidate.substringAfter("--", "")
        return when {
            held.isEmpty() || candidate.isEmpty() -> false
            held.equals(candidate, ignoreCase = true) -> true
            upstream.isNotEmpty() && held.equals(upstream, ignoreCase = true) -> true
            else -> {
                val parts = candidate.lowercase(Locale.ROOT).split('-', '.', '_', ' ', '[', ']').toSet()
                val words = held.lowercase(Locale.ROOT).split(' ', '-', '.', '_').filter(String::isNotEmpty)
                words.isNotEmpty() && parts.containsAll(words)
            }
        }
    }
}

/** Evaluates one row from `/api/accounts` against its head's pool entry and candidate model selectors. */
internal class AccountEvaluator(private val times: LocalTimeText = LocalTimeText()) {
    private val reasons = AvailabilityReasonText(times)

    fun evaluate(
        row: JsonObject,
        head: String,
        poolEntry: JsonObject?,
        candidateModels: List<String>,
        nowSeconds: Long,
    ): AccountStatusView {
        val descriptor = AccountDescriptor(
            label = AvailabilityJsonRead.labelForHead(row, head),
            name = AvailabilityJsonRead.nonBlank(row, "display_name"),
            kind = AvailabilityJsonRead.nonBlank(row, "kind"),
            plan = AvailabilityJsonRead.nonBlank(row, "plan"),
        )
        val usage = AccountUsageSummary(
            fiveHourUsedPercent = currentUsedPercent(row, FIVE_HOUR_PREFIX, nowSeconds),
            sevenDayUsedPercent = currentUsedPercent(row, SEVEN_DAY_PREFIX, nowSeconds),
        )
        val authBlock = authBlockOf(row, poolEntry, nowSeconds)
        val exhausted = if (authBlock == null) wholeAccountExhausted(row, poolEntry, nowSeconds) else null
        return when {
            authBlock != null -> AccountStatusView(
                descriptor,
                AvailabilityStatus.UNAUTHENTICATED,
                authBlock.reason,
                authBlock.resetEpochSeconds,
                AccountStatusDetails(usage, AccountModelAvailability()),
            )
            exhausted != null -> AccountStatusView(
                descriptor,
                AvailabilityStatus.EXHAUSTED,
                exhausted.reason,
                exhausted.resetEpochSeconds,
                AccountStatusDetails(
                    usage,
                    AccountModelAvailability(
                        availableModels = emptyList(),
                        heldModels = candidateModels.map { HeldModel(it, exhausted.resetEpochSeconds) },
                    ),
                ),
            )
            else -> evaluateModelHolds(descriptor, usage, heldEntriesOf(row, poolEntry, nowSeconds), candidateModels)
        }
    }

    private fun evaluateModelHolds(
        descriptor: AccountDescriptor,
        usage: AccountUsageSummary,
        heldEntries: List<HeldModel>,
        candidateModels: List<String>,
    ): AccountStatusView {
        if (heldEntries.isEmpty()) {
            return AccountStatusView(
                descriptor,
                AvailabilityStatus.AVAILABLE,
                null,
                null,
                AccountStatusDetails(usage, AccountModelAvailability(availableModels = candidateModels)),
            )
        }
        if (candidateModels.isEmpty()) {
            val earliest = heldEntries.mapNotNull(HeldModel::resetsAtEpochSeconds).minOrNull()
            return AccountStatusView(
                descriptor,
                AvailabilityStatus.PARTIAL,
                null,
                earliest,
                AccountStatusDetails(usage, AccountModelAvailability(emptyList(), heldEntries)),
            )
        }
        val available = mutableListOf<String>()
        val heldConcrete = mutableListOf<HeldModel>()
        candidateModels.forEach { candidate ->
            val matched = heldEntries.filter { ModelMatcher.matches(it.model, candidate) }
            if (matched.isEmpty()) {
                available += candidate
            } else {
                heldConcrete += HeldModel(candidate, matched.mapNotNull(HeldModel::resetsAtEpochSeconds).maxOrNull())
            }
        }
        val reportedHeld = heldConcrete.ifEmpty { heldEntries }
        val earliest = reportedHeld.mapNotNull(HeldModel::resetsAtEpochSeconds).minOrNull()
        val allHeld = available.isEmpty()
        val status = if (allHeld) AvailabilityStatus.EXHAUSTED else AvailabilityStatus.PARTIAL
        val reason = if (allHeld) reasons.allModelsHeldReason(earliest) else null
        return AccountStatusView(
            descriptor,
            status,
            reason,
            earliest,
            AccountStatusDetails(usage, AccountModelAvailability(available, reportedHeld)),
        )
    }

    private fun authBlockOf(row: JsonObject, poolEntry: JsonObject?, nowSeconds: Long): BlockDecision? {
        val present = AvailabilityJsonRead.firstBool(row, poolEntry, "credential_present")
        val ownerBlock = AvailabilityJsonRead.nonBlank(row, "owner_block")
        val refusal = AvailabilityJsonRead.nonBlank(row, "refusal")
        return when {
            present == false -> BlockDecision(refusal ?: "not signed in", null)
            ownerBlock != null -> BlockDecision(ownerBlock, null)
            AvailabilityJsonRead.boolOf(row, "token_renews") == true -> BlockDecision(refusal ?: "token expired", null)
            else -> authExclusionBlock(row, poolEntry, refusal, nowSeconds)
        }
    }

    private fun authExclusionBlock(
        row: JsonObject,
        poolEntry: JsonObject?,
        refusal: String?,
        nowSeconds: Long,
    ): BlockDecision? {
        val nowMillis = TimeUnit.SECONDS.toMillis(nowSeconds)
        val excludedUntilMs = AvailabilityJsonRead.firstLong(row, poolEntry, "auth_excluded_until_epoch_millis")
        val exclusionReason = AvailabilityJsonRead.firstNonBlank(row, poolEntry, "auth_exclusion_reason")
        if (excludedUntilMs != null && excludedUntilMs > nowMillis) {
            return BlockDecision(exclusionReason ?: "auth excluded", ceilSeconds(excludedUntilMs))
        }
        val unavailable = AvailabilityJsonRead.firstBool(row, poolEntry, AVAILABLE_KEY) == false
        if (!unavailable) return null
        val reason = exclusionReason ?: refusal?.takeIf { isCredentialRefusal(it, row, poolEntry, nowSeconds) }
        return reason?.let { BlockDecision(it, null) }
    }

    private fun isCredentialRefusal(
        refusal: String?,
        row: JsonObject,
        poolEntry: JsonObject?,
        nowSeconds: Long,
    ): Boolean {
        if (refusal == null) return false
        val lower = refusal.lowercase(Locale.ROOT)
        val mentionsLimit = "subscription limit" in lower || "plan limit" in lower || "quota" in lower
        val poolBlocked = JsonScalars.long(poolEntry, "blocked_until_epoch_seconds")?.let { it > nowSeconds } == true
        val windowFull = windowExhausted(row, FIVE_HOUR_PREFIX, nowSeconds) ||
            windowExhausted(row, SEVEN_DAY_PREFIX, nowSeconds)
        return !mentionsLimit && !poolBlocked && !windowFull
    }

    private fun wholeAccountExhausted(row: JsonObject, poolEntry: JsonObject?, nowSeconds: Long): BlockDecision? {
        val fiveFull = windowExhausted(row, FIVE_HOUR_PREFIX, nowSeconds)
        val sevenFull = windowExhausted(row, SEVEN_DAY_PREFIX, nowSeconds)
        val fiveReset = JsonScalars.long(row, "${FIVE_HOUR_PREFIX}_reset_epoch_seconds")?.takeIf { it > nowSeconds }
        val sevenReset = JsonScalars.long(row, "${SEVEN_DAY_PREFIX}_reset_epoch_seconds")?.takeIf { it > nowSeconds }
        val poolBlock = JsonScalars.long(poolEntry, "blocked_until_epoch_seconds")?.takeIf { it > nowSeconds }
        if (fiveFull || sevenFull) {
            val reset = listOfNotNull(
                fiveReset.takeIf { fiveFull },
                sevenReset.takeIf { sevenFull },
                poolBlock,
            ).maxOrNull()
            return BlockDecision(reasons.windowExhaustedReason(fiveFull, sevenFull, reset), reset)
        }
        val rowAvailable = AvailabilityJsonRead.firstBool(row, poolEntry, AVAILABLE_KEY)
        if (rowAvailable == false) {
            val reset = poolBlock ?: listOfNotNull(fiveReset, sevenReset).minOrNull()
            val detail = reset?.let { "quota limit reached, resets ${times.at(it)}" } ?: "quota limit reached"
            return BlockDecision(detail, reset)
        }
        return null
    }

    private fun windowExhausted(row: JsonObject, prefix: String, nowSeconds: Long): Boolean {
        val used = AvailabilityJsonRead.doubleOf(row, "${prefix}_used_percent") ?: return false
        val reset = JsonScalars.long(row, "${prefix}_reset_epoch_seconds")
        val expired = reset != null && reset <= nowSeconds
        val currentFlag = AvailabilityJsonRead.boolOf(row, "${prefix}_current")
        val isCurrent = currentFlag ?: (reset != null && reset > nowSeconds)
        return used >= EXHAUSTED_USED_PERCENT && !expired && isCurrent
    }

    private fun heldEntriesOf(row: JsonObject, poolEntry: JsonObject?, nowSeconds: Long): List<HeldModel> {
        val byModel = LinkedHashMap<String, Long?>()
        collectExplicitHolds(row, poolEntry, nowSeconds, byModel)
        collectModelWeeks(row, nowSeconds, byModel)
        return byModel.map { (model, reset) -> HeldModel(model, reset) }
    }

    private fun collectExplicitHolds(
        row: JsonObject,
        poolEntry: JsonObject?,
        nowSeconds: Long,
        into: MutableMap<String, Long?>,
    ) {
        val rawHolds = AvailabilityJsonRead.arrayObjects(row, MODELS_HELD_KEY) +
            AvailabilityJsonRead.arrayObjects(poolEntry, MODELS_HELD_KEY)
        rawHolds.forEach { held ->
            val model = AvailabilityJsonRead.nonBlank(held, HELD_MODEL_FIELD) ?: return@forEach
            val until = JsonScalars.long(held, "until_epoch_seconds")
            if (until == null || until > nowSeconds) {
                into[model] = listOfNotNull(into[model], until).maxOrNull()
            }
        }
    }

    private fun collectModelWeeks(
        row: JsonObject,
        nowSeconds: Long,
        into: MutableMap<String, Long?>,
    ) {
        val fallback = JsonScalars.long(row, "seven_day_reset_epoch_seconds")?.takeIf { it > nowSeconds }
        AvailabilityJsonRead.arrayObjects(row, "seven_day_models").forEach { week ->
            val model = AvailabilityJsonRead.nonBlank(week, HELD_MODEL_FIELD) ?: return@forEach
            val used = AvailabilityJsonRead.doubleOf(week, "used_percent") ?: return@forEach
            val resetsAt = JsonScalars.long(week, "resets_at")
            val active = resetsAt == null || resetsAt > nowSeconds
            if (used >= EXHAUSTED_USED_PERCENT && active) {
                val existingKey = into.keys.firstOrNull { it.equals(model, ignoreCase = true) } ?: model
                into[existingKey] = listOfNotNull(into[existingKey], resetsAt ?: fallback).maxOrNull()
            }
        }
    }

    private fun currentUsedPercent(row: JsonObject, prefix: String, nowSeconds: Long): Double? {
        val used = AvailabilityJsonRead.doubleOf(row, "${prefix}_used_percent") ?: return null
        val reset = JsonScalars.long(row, "${prefix}_reset_epoch_seconds")
        val expired = reset != null && reset <= nowSeconds
        val currentFlag = AvailabilityJsonRead.boolOf(row, "${prefix}_current")
        return used.takeIf { !expired && currentFlag != false }
    }

    private fun ceilSeconds(millis: Long): Long {
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis)
        return if (TimeUnit.SECONDS.toMillis(seconds) < millis) seconds + 1L else seconds
    }

    private data class BlockDecision(
        val reason: String,
        val resetEpochSeconds: Long?,
    )
}

// why: quota windows report usage on a 0-100 scale, so >= 100.0 means the active window is fully spent.
private const val EXHAUSTED_USED_PERCENT = 100.0
private const val FIVE_HOUR_PREFIX = "five_hour"
private const val SEVEN_DAY_PREFIX = "seven_day"
private const val MODELS_HELD_KEY = "models_held"
private const val HELD_MODEL_FIELD = "model"
private const val AVAILABLE_KEY = "available"
