package splice.head

import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow

private const val MS_PER_S = 1_000L
private const val HOUR_S = 3_600L
private const val FIVE_HOURS_S = 18_000L
private const val WEEK_RESET_AFTER_S = 82_800L
private const val WEEK_S = 604_800L
private const val WEEK_USED_PERCENT = 20.0

/** A plus plan read now, with [usedPercent] of its five hours spent: they reset in an hour, its week a day later. */
internal fun plusPlanQuota(usedPercent: Double): QuotaSnapshot {
    val reset = System.currentTimeMillis() / MS_PER_S + HOUR_S
    return QuotaSnapshot(
        fiveHour = QuotaWindow(usedPercent, reset, FIVE_HOURS_S),
        sevenDay = QuotaWindow(WEEK_USED_PERCENT, reset + WEEK_RESET_AFTER_S, WEEK_S),
        plan = "plus",
    )
}
