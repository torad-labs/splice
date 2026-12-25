// NEW: the account state status, doctor and control surfaces read (a view of the pool, an account, its quota and its
// credential standing), moved verbatim from AccountSelection.kt, which keeps the selection itself. Same package: no call
// site changes.
package splice.upstream.credentials

import splice.core.failure.AccountBlock
import splice.core.usage.ModelQuota
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaFull
import splice.core.usage.QuotaFullWindow
import splice.core.usage.QuotaSnapshot

/** Masked account state for status, doctor and control surfaces. */
public data class AccountView(
    val label: String,
    val primary: Boolean,
    val selected: Boolean,
    val plan: String?,
    val available: Boolean,
    /** Both quota windows and their observation time; V4-132 added each window's own reported length. */
    val quota: AccountQuotaReading = AccountQuotaReading(),
    val credential: AccountCredentialReading = AccountCredentialReading(),
)

/** The plan windows the provider named spent on an account while they hold: the whole login's, which refuses every
 *  turn, and each model's week, which refuses that model's turns alone, the soonest reset first. */
public data class AccountHolds(val wholeLogin: PlanLimit? = null, val models: List<PlanLimit> = emptyList())

/** An account's quota as a status surface reads it: its two windows and when they were observed, epoch SECONDS (the
 *  reset fields' unit), or null when its tracker names no observation. */
public data class AccountQuotaReading(
    val fiveHour: AccountWindowReading = AccountWindowReading(),
    val sevenDay: AccountWindowReading = AccountWindowReading(),
    val observedAtEpochSeconds: Long? = null,
    /** Each model's own weekly window, where the provider reports one (Claude). */
    val sevenDayModels: List<ModelQuota> = emptyList(),
    /** Epoch SECONDS the provider last answered with no usage for this account (QuotaSnapshot.answeredEmpty). */
    val noUsageAtEpochSeconds: Long? = null,
    /** The plan windows the provider named spent on this account, as it named them: [AccountHolds.wholeLogin] holds it
     *  for every model, each of [AccountHolds.models] for one model alone (Nov 3, 2026). */
    val holds: AccountHolds = AccountHolds(),
    /** The window the selector reads full ([AccountAvailability.fullReading]), and its reset: the later one when both
     *  are. A reading, not a refusal: such a login still serves, after every login with room. */
    val readsFull: QuotaFull? = null,
)

/** One quota window of an account as a status surface reads it: how full it is, when it resets (epoch SECONDS) and
 *  its own reported length in seconds. Every field is null when the account's tracker names no such window. */
public data class AccountWindowReading(
    val usedPercent: Double? = null,
    val resetEpochSeconds: Long? = null,
    val windowSeconds: Long? = null,
)

/** An account's credential standing as a status surface reads it: whether splice can load it, and the timed
 *  authentication hold, if any, that keeps it out of selection, with the reason. */
public data class AccountCredentialReading(
    val present: Boolean = true,
    val excludedUntilEpochMillis: Long? = null,
    val exclusionReason: String? = null,
    /** Set while the provider refuses the login until its owner acts, which no sign-in changes. */
    val block: AccountBlock? = null,
    /** An expired token its own client renews the next time it runs: it cannot send, and nobody signs in again. */
    val renewable: Boolean = false,
    /** Refused at its last sign-in, its hold run out, and not served since: selectable, and nothing says it works. */
    val unproven: Boolean = false,
)

/** One account as the operator surfaces read it at [at]: for a turn of [model], or as the console shows the login when
 *  [model] is null (Nov 3, 2026). Moved out of AccountPool, which keeps the selection, when the turn's model made that
 *  file a god object by the concentration law's measure. */
internal class AccountViewing(private val at: Long, private val model: String?) {
    operator fun invoke(account: PoolAccount, selected: String?): AccountView {
        val snapshot = account.quotaSnapshot
        val credential = account.credentialStatus(at)
        return AccountView(
            label = account.label,
            primary = account.primary,
            selected = account.label == selected,
            plan = snapshot?.plan,
            available = AccountAvailability.available(account, at, model),
            quota = AccountQuotaReading(
                fiveHour = AccountWindowReading(
                    usedPercent = snapshot?.fiveHour?.usedPercent,
                    resetEpochSeconds = snapshot?.fiveHour?.resetsAt,
                    // V4-132 (GET /api/accounts, FEATURES.md §4.5): the window's own reported LENGTH,
                    // dropped by every projection before this row even though QuotaWindow has carried it
                    // since Quota.kt:14 — a provider that reports a 30-day period (Grok) or a 7-day one
                    // must not be rendered as though both were the same "weekly" bar.
                    windowSeconds = snapshot?.fiveHour?.windowSeconds,
                ),
                sevenDay = AccountWindowReading(
                    usedPercent = snapshot?.sevenDay?.usedPercent,
                    resetEpochSeconds = snapshot?.sevenDay?.resetsAt,
                    windowSeconds = snapshot?.sevenDay?.windowSeconds,
                ),
                observedAtEpochSeconds = snapshot?.observedAtEpochSeconds,
                sevenDayModels = snapshot?.models.orEmpty(),
                noUsageAtEpochSeconds = snapshot?.takeIf { it.answeredEmpty }
                    ?.let { java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(it.updatedAt) },
                holds = AccountHolds(account.cooldown.planHold.live(), account.cooldown.planHold.models()),
                readsFull = readsFull(snapshot),
            ),
            credential = AccountCredentialReading(
                present = credential.credentialPresent,
                excludedUntilEpochMillis = credential.excludedUntilEpochMillis,
                exclusionReason = credential.reason,
                block = credential.block,
                renewable = credential.renewable,
                unproven = credential.unproven,
            ),
        )
    }

    /** The window the selector passes the login over for, by its own test ([AccountAvailability.exhausted]). */
    private fun readsFull(snapshot: QuotaSnapshot?): QuotaFull? = listOfNotNull(
        snapshot?.fiveHour?.let { QuotaFullWindow.FIVE_HOUR to it },
        snapshot?.sevenDay?.let { QuotaFullWindow.SEVEN_DAY to it },
    ).filter { (_, window) -> AccountAvailability.exhausted(window, at) }
        .mapNotNull { (name, window) -> window.resetsAt?.let { QuotaFull(name, it) } }
        .maxByOrNull { it.resetsAtEpochSeconds }
}

/** One session's safe pool projection. */
public data class AccountPoolView(
    val selectedLabel: String?,
    val accounts: List<AccountView>,
    val lastSwitch: AccountSwitch?,
    /** The selector's blocking horizon for each account, in epoch seconds; absent means no reported deadline. */
    val blockedUntilEpochSecondsByLabel: Map<String, Long> = emptyMap(),
    /** The login the command moves to when the one it would use next runs out; null when none could serve. */
    val followingLabel: String? = null,
)
