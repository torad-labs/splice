// NEW: Nov 13, 2026: a command with one login is told of as well. LoginNotices read a command by the models its pool
// saw turns ask for, and a command with one login has no pool, so it never had a notice. That day a command's only
// login passed both marks of its week hours before it ran out, was refused until four days later, two sessions
// waited, and nothing was said. A command with one login is always on its last one.
//
// IT IS READ BY ITS PLAN'S OWN WINDOWS, the fullest still running of the 5-hour limit, the weekly limit and a model's
// week: no pool says which model its turns ask for. A login whose provider reports no window says nothing, so an
// API key or a local runtime never does.
//
// OUT IS A WINDOW THAT READS USED UP, or a model its provider refused until a time still ahead. No pool holds a single
// login, so nothing else says it is out, and the window's own reset is when it comes back.
package splice.diagnostics.doctor.accounts

import splice.accounts.pool.HeadAccountView
import splice.upstream.credentials.AccountResetText
import kotlin.math.roundToInt

// why: a provider reports a window that is spent as 100.
internal const val USED_UP_PERCENT = 100.0

/** What is said of [head]'s one account at [atSeconds], read from its [login], which a person knows as [name] and
 *  which is one of [among]. */
internal class OneLoginNotice(
    private val head: String,
    private val login: HeadAccountView,
    private val name: String,
    private val atSeconds: Long,
    among: Int = 1,
) {
    private val lead = if (among == 1) "$head has one login" else "$head's logins are all of one account"

    /** The login's fullest window still running; null where its provider reports none. */
    private val fullest: LimitWindow? = login.quota.let { quota ->
        val weeks = quota.sevenDayModels.filter { it.runsAt(atSeconds) }
            .map { LimitWindow("${it.model} week", it.usedPercent, it.resetsAt) }
        val plan = listOfNotNull(
            quota.sevenDay.usedPercent?.let { LimitWindow("weekly limit", it, quota.sevenDay.resetEpochSeconds) },
            quota.fiveHour.usedPercent?.let { LimitWindow("5-hour limit", it, quota.fiveHour.resetEpochSeconds) },
        )
        val refused = quota.holds.models.map { LimitWindow("${it.model} limit", USED_UP_PERCENT, it.resetEpochSeconds) }
        (refused + weeks + plan).filter { it.resetsAt == null || it.resetsAt > atSeconds }.maxByOrNull { it.percent }
    }

    /** How much of that window is used. */
    val percent: Double get() = fullest?.percent ?: 0.0

    /** That the login is out, or past [NEAR_MARK] of a limit; null below the mark and with no window. */
    fun notice(): LoginNotice? = fullest?.let { if (it.percent >= USED_UP_PERCENT) out(it) else near(it) }

    private fun out(window: LimitWindow): LoginNotice {
        val back = window.resetsAt?.let { " It comes back ${AccountResetText.forPerson(it)}." }.orEmpty()
        return LoginNotice(
            head,
            "$head|login|$LOGIN_NOTICE_NONE",
            "$lead, and $name has used up its ${window.words}, so sessions on $head are waiting.$back",
        )
    }

    /** The same notice from the mark on, so it is said once (LoginNotices, Nov 17, 2026). */
    private fun near(window: LimitWindow): LoginNotice? {
        if (window.percent < NEAR_MARK) return null
        val resets = window.resetsAt?.let { ", which resets ${AccountResetText.forPerson(it)}" }.orEmpty()
        return LoginNotice(
            head,
            "$head|login|${window.words}|$NEAR_MARK",
            "$lead, and $name has used ${window.percent.roundToInt()}% of its ${window.words}$resets. " +
                "When it runs out, sessions on $head wait.",
        )
    }
}
