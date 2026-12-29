// NEW: what the pool tests share: the login a selection took, and one usage reading of a login.
package splice.upstream.credentials

import splice.core.usage.QuotaSnapshot
import splice.core.usage.QuotaWindow

/** [AccountPool.select] returns a sealed [Selection]; the chosen-case tests read the account. */
internal fun AccountPool.chosen(sessionId: String?): AccountSelection =
    when (val selection = select(sessionId)) {
        is Selection.Chosen -> selection.account
        is Selection.Exhausted -> throw AssertionError("expected a chosen account, got exhausted")
    }

/** One reading of both windows, at the lengths Anthropic reports them. */
internal fun quotaReading(five: Double = 0.0, weekly: Double = 0.0, reset: Long? = 2_000L): QuotaSnapshot =
    QuotaSnapshot(
        fiveHour = QuotaWindow(five, reset, 18_000L),
        sevenDay = QuotaWindow(weekly, reset, 604_800L),
    )
