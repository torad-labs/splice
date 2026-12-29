// NEW: server mode (docs/specs/server-mode.md, F5, person-budgets). What each person and each team has spent today and
// this month, on the server's clock, counted from the ledger's rows as they are written and, at boot, from every row
// the ledger already holds: so a restart forgets no spend. A row is a team's spend when it ran under that team, and it
// counts at its price from the model's rate card; a row with no price counts nothing.
package splice.server.budget

import splice.server.ledger.LedgerRow
import splice.server.ledger.RowWatch
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Whom a budget or a spend is of: one person, or everyone on one team. */
internal enum class SpendScope(public val wire: String) {
    PERSON("person"),
    TEAM("team"),
}

internal class ServerSpend(private val clock: Clock, private val zone: ZoneId = ZoneId.systemDefault()) : RowWatch {
    // USD by scope, name and day or month, as `person|ada@team.example|2026-11-16` and `team|core|2026-11`. Only today
    // and this month are ever asked for, so a day or a month that has passed is dropped, and a row of one is not kept.
    private val spent = ConcurrentHashMap<String, Double>()

    // The day [spent] was last cleared of passed days and months for.
    @Volatile
    private var clearedFor: LocalDate = clock.instant().atZone(zone).toLocalDate()

    override fun counted(row: LedgerRow) {
        val cost = row.costUsd ?: return
        val day = Instant.parse(row.at).atZone(zone).toLocalDate()
        val today = today()
        val month = YearMonth.from(day)
        if (!day.isBefore(today)) add(row, day.toString(), cost)
        if (!month.isBefore(YearMonth.from(today))) add(row, month.toString(), cost)
    }

    /** What [name] has spent today, in USD. */
    fun today(scope: SpendScope, name: String): Double = spent[key(scope, name, today().toString())] ?: 0.0

    /** What [name] has spent this month, in USD. */
    fun month(scope: SpendScope, name: String): Double =
        spent[key(scope, name, YearMonth.from(today()).toString())] ?: 0.0

    private fun add(row: LedgerRow, period: String, cost: Double) {
        spent.merge(key(SpendScope.PERSON, row.person, period), cost, Double::plus)
        row.team?.let { spent.merge(key(SpendScope.TEAM, it, period), cost, Double::plus) }
    }

    /** Today on the server's clock. The first time it is a new day, the days and months before it are dropped. */
    private fun today(): LocalDate {
        val today = clock.instant().atZone(zone).toLocalDate()
        if (today != clearedFor) {
            clearedFor = today
            val month = YearMonth.from(today).toString()
            spent.keys.removeIf { passed(it.substringAfterLast('|'), today.toString(), month) }
        }
        return today
    }

    /** Whether [period], a day or a month as a key names it, is before [today] or before this [month]. */
    private fun passed(period: String, today: String, month: String): Boolean =
        period < if (period.length == today.length) today else month

    private fun key(scope: SpendScope, name: String, period: String): String = "${scope.wire}|$name|$period"
}
