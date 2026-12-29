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
        is BudgetAsk.Read -> change(read.patch, actor)
    }

    private suspend fun change(patch: BudgetPatch, actor: String): ServerAnswer = when (val came = book.change(patch)) {
        is BudgetChange.Saved -> saved(came.setting, actor)
        is BudgetChange.Removed -> removed(came.setting, actor)
        BudgetChange.Unset -> {
            val whose = "${patch.scope} ${LogSafe.str(patch.name)}"
            refused("$whose has no budget: name a daily_usd, a monthly_usd or both")
        }
        BudgetChange.BadAction -> refused("action must be block or warn")
        BudgetChange.Retired -> ServerStateWrite.retired
    }

    private suspend fun removed(setting: BudgetSetting, actor: String): ServerAnswer {
        log("[server] budget of ${setting.scope} ${LogSafe.str(setting.name)} removed\n")
        val reply = buildJsonObject {
            put("scope", setting.scope)
            put("name", setting.name)
            put("removed", true)
        }
        audit?.record(actor, "budget.remove", "${setting.scope}:${setting.name}", reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    private suspend fun saved(setting: BudgetSetting, actor: String): ServerAnswer {
        log("[server] budget of ${setting.scope} ${LogSafe.str(setting.name)} set\n")
        val reply = row(gate.reading(setting))
        audit?.record(actor, "budget.set", "${setting.scope}:${setting.name}", reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    /** The change [body] asks for, or why it is none. */
    private fun read(body: JsonObject?): BudgetAsk {
        val scope = SpendScope.entries.firstOrNull { it.wire == JsonScalars.str(body, "scope") }
            ?: return BudgetAsk.Unread("scope must be person or team")
        val name = nameOf(scope, JsonScalars.str(body, "name"))
            ?: return BudgetAsk.Unread(if (scope == SpendScope.PERSON) INVALID_OWNER_NAME else "name must be a team")
        val daily = limit(body?.get(DAILY))
        val monthly = limit(body?.get(MONTHLY))
        if (daily == null || monthly == null) return BudgetAsk.Unread(NOT_A_LIMIT)
        return BudgetAsk.Read(BudgetPatch(scope.wire, name, daily, monthly, JsonScalars.str(body, "action")))
    }

    private fun nameOf(scope: SpendScope, name: String?): String? = when (scope) {
        SpendScope.PERSON -> name?.let(ServerOwnerIds::read)
        SpendScope.TEAM -> name?.trim()?.takeIf(String::isNotEmpty)
    }

    /** What a request [asked] of a limit: to keep it when it names none, to take it back when it names null, else to
     *  set it; null when what it names is not a positive amount. */
    private fun limit(asked: JsonElement?): LimitAsk? {
        if (asked == null) return LimitAsk(keeps = true)
        if (asked is JsonNull) return LimitAsk(keeps = false)
        val number = (asked as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
        return number?.takeIf { it > 0.0 && it.isFinite() }?.let { LimitAsk(keeps = false, value = it) }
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

    /** The change a request asked for, or why it is none. */
    private sealed class BudgetAsk {
        data class Read(val patch: BudgetPatch) : BudgetAsk()

        data class Unread(val why: String) : BudgetAsk()
    }
}

private const val DAILY = "daily_usd"
private const val MONTHLY = "monthly_usd"
private const val NOT_A_LIMIT = "daily_usd and monthly_usd must each be a positive number, or null for no limit"
private const val INVALID_OWNER_NAME = "name must be an email or a plain owner ID such as docs-bot"
