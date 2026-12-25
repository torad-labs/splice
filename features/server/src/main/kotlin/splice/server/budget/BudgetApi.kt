// NEW: server mode (docs/specs/server-mode.md, F5, person-budgets). The budgets' operations, as the CLI asks them
// through the control plane:
//
//   set    {"scope": "person"|"team", "name", "daily_usd"?, "monthly_usd"?, "action"?: "block"|"warn"}
//          sets one budget, keeping the limit it already had where the request names none and taking back one it
//          names as null; a budget left with no limit is removed, answered {"scope", "name", "removed": true}, and the
//          person or team is held to what they were without one
//   list   {"budgets": [{"scope", "name", "daily_usd", "monthly_usd", "action", "spent_today_usd",
//          "spent_month_usd", "state": "ok"|"over"}]}
package splice.server.budget

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import splice.core.config.KnobWords
import splice.core.topology.identity.ServerOwnerIds
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.server.audit.CONTROL_ACTOR
import splice.server.audit.ServerAudit
import splice.server.routes.ServerAnswer
import splice.server.state.ServerStateWrite

public class BudgetApi internal constructor(
    private val book: BudgetBook,
    private val gate: BudgetGate,
    private val log: LogSink,
    private val audit: ServerAudit? = null,
) {
    /** Every budget set, with what was spent against it. */
    public fun list(): ServerAnswer {
        val rows = gate.readings().map(::row)
        val body = buildJsonObject { put("budgets", buildJsonArray { rows.forEach(::add) }) }
        return ServerAnswer.Done(HttpStatusCode.OK, body)
    }

    internal suspend fun sealForHandover() = book.sealForHandover()

    /** Sets the budget [body] names, or removes it when that leaves it no limit. */
    public suspend fun set(
        body: JsonObject?,
        actor: String = CONTROL_ACTOR,
    ): ServerAnswer = when (val read = read(body)) {
        is BudgetAsk.Unread -> refused(read.why)
        is BudgetAsk.Read -> save(read.setting, actor)
        is BudgetAsk.Removal -> remove(read.setting, actor)
    }

    private suspend fun remove(setting: BudgetSetting, actor: String): ServerAnswer {
        if (!book.remove(setting)) return ServerStateWrite.retired
        log("[server] budget of ${setting.scope} ${LogSafe.str(setting.name)} removed\n")
        val reply = buildJsonObject {
            put("scope", setting.scope)
            put("name", setting.name)
            put("removed", true)
        }
        audit?.record(actor, "budget.remove", "${setting.scope}:${setting.name}", reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    private suspend fun save(setting: BudgetSetting, actor: String): ServerAnswer {
        val set = book.set(setting) ?: return ServerStateWrite.retired
        log("[server] budget of ${set.scope} ${LogSafe.str(set.name)} set\n")
        val reply = row(gate.readings().first { it.setting == set })
        audit?.record(actor, "budget.set", "${set.scope}:${set.name}", reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    /** The budget [body] asks for, or why it is none. */
    private fun read(body: JsonObject?): BudgetAsk {
        val scope = SpendScope.entries.firstOrNull { it.wire == JsonScalars.str(body, "scope") }
            ?: return BudgetAsk.Unread("scope must be person or team")
        val name = nameOf(scope, JsonScalars.str(body, "name"))
            ?: return BudgetAsk.Unread(if (scope == SpendScope.PERSON) INVALID_OWNER_NAME else "name must be a team")
        return settingOf(scope, name, body)
    }

    /** The budget of [name] [body] sets, keeping the limits and action it had where [body] names none. */
    private fun settingOf(scope: SpendScope, name: String, body: JsonObject?): BudgetAsk {
        val was = book.of(scope, name)
        val daily = limit(body?.get(DAILY), was?.dailyUsd)
        val monthly = limit(body?.get(MONTHLY), was?.monthlyUsd)
        val action = JsonScalars.str(body, "action") ?: was?.action ?: KnobWords.BUDGET_BLOCK
        return when {
            daily == null || monthly == null -> BudgetAsk.Unread(NOT_A_LIMIT)
            daily.value == null && monthly.value == null -> unlimited(scope, name, was)
            action !in ACTIONS -> BudgetAsk.Unread("action must be block or warn")
            else -> BudgetAsk.Read(BudgetSetting(scope.wire, name, daily.value, monthly.value, action))
        }
    }

    /** What a request that leaves the budget of [name] no limit asks: to remove the one that [was] set, if any. */
    private fun unlimited(scope: SpendScope, name: String, was: BudgetSetting?): BudgetAsk {
        if (was != null) return BudgetAsk.Removal(was)
        val whose = "${scope.wire} ${LogSafe.str(name)}"
        return BudgetAsk.Unread("$whose has no budget: name a daily_usd, a monthly_usd or both")
    }

    private fun nameOf(scope: SpendScope, name: String?): String? = when (scope) {
        SpendScope.PERSON -> name?.let(ServerOwnerIds::read)
        SpendScope.TEAM -> name?.trim()?.takeIf(String::isNotEmpty)
    }

    /** The limit a request [asked] for, none when it takes the limit back, else the one it [had]: wrapped, so a limit
     *  the request could not give as a positive number is null itself. */
    private fun limit(asked: JsonElement?, had: Double?): Limit? {
        if (asked == null) return Limit(had)
        if (asked is JsonNull) return Limit(null)
        val number = (asked as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it > 0.0 }
        return number?.let(::Limit)
    }

    private fun row(reading: BudgetReading): JsonObject = buildJsonObject {
        val setting = reading.setting
        put("scope", setting.scope)
        put("name", setting.name)
        put(DAILY, setting.dailyUsd)
        put(MONTHLY, setting.monthlyUsd)
        put("action", setting.action)
        put("spent_today_usd", reading.spentToday)
        put("spent_month_usd", reading.spentMonth)
        put("state", if (reading.over) "over" else "ok")
    }

    private fun refused(why: String): ServerAnswer = ServerAnswer.Refused(HttpStatusCode.BadRequest, why)

    /** A limit as a request leaves it: [value] USD, or none. */
    private data class Limit(val value: Double?)

    /** A budget as a request asked for it, or why it is none. */
    private sealed class BudgetAsk {
        data class Read(val setting: BudgetSetting) : BudgetAsk()

        /** [setting] was set, and the request takes back every limit it has. */
        data class Removal(val setting: BudgetSetting) : BudgetAsk()

        data class Unread(val why: String) : BudgetAsk()
    }
}

private const val DAILY = "daily_usd"
private const val MONTHLY = "monthly_usd"
private val ACTIONS = setOf(KnobWords.BUDGET_BLOCK, KnobWords.BUDGET_WARN)
private const val NOT_A_LIMIT = "daily_usd and monthly_usd must each be a positive number, or null for no limit"
private const val INVALID_OWNER_NAME = "name must be an email or a plain owner ID such as docs-bot"
