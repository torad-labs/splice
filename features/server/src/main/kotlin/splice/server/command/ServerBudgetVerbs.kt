// NEW: server mode (docs/specs/server-mode.md, F5, person-budgets): `splice server budget set|remove|list`,
// the operator's budgets for a person or a team, priced at the models' rate cards:
//
//   budget set --person <email>|--team <name> [--daily-usd N|none] [--monthly-usd N|none] [--action block|warn]
//                       sets one, keeping the limit and action it already had where a flag is not given; `none` takes a
//                       limit back
//   budget remove --person <email>|--team <name>
//                       removes one, so a person is held to `[server.budgets]` again
//   budget list [--json] every budget, with what was spent against it today and this month, and whether it is over
package splice.server.command

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.JSON_SWITCH
import splice.daemonclient.command.VerbArgsParser

internal class ServerBudgetVerbs(private val ask: ControlAsk) {
    private val lines = BudgetLines()

    /** `budget set --person <email>|--team <name> [--daily-usd N|none] [--monthly-usd N|none] [--action block|warn]` */
    fun set(args: List<String>): Int? {
        val parsed = VerbArgsParser(WHOSE + SETTINGS.keys, emptySet()).parse(args)
            ?.takeIf { it.words.isEmpty() } ?: return null
        return send(parsed.values)
    }

    /** `budget remove --person <email>|--team <name>`: both its limits are taken back. */
    fun remove(args: List<String>): Int? {
        val parsed = VerbArgsParser(WHOSE, emptySet()).parse(args)?.takeIf { it.words.isEmpty() } ?: return null
        return send(parsed.values + LIMITS.associateWith { LIMIT_TAKEN_BACK })
    }

    private fun send(flags: Map<String, String>): Int? {
        val body = bodyOf(flags) ?: return null
        return ask.managed(ControlRequest("PUT", BUDGETS_PATH, body)) { lines.budget(it) }
    }

    /** `budget list [--json]` */
    fun list(args: List<String>): Int? {
        val parsed = VerbArgsParser(emptySet(), setOf(JSON_SWITCH)).parse(args)?.takeIf { it.words.isEmpty() }
            ?: return null
        return ask.managed(ControlRequest("GET", BUDGETS_PATH), JSON_SWITCH in parsed.switches) { lines.budgets(it) }
    }

    /** `{"scope", "name", "daily_usd"?, "monthly_usd"?, "action"?}` from [flags]; null unless exactly one of `--person`
     *  and `--team` is given. A limit of `none` is sent as null, and one that is no number as written, so the daemon
     *  says what is wrong with it. */
    private fun bodyOf(flags: Map<String, String>): JsonObject? {
        val person = flags[PERSON_FLAG]
        val team = flags[TEAM_FLAG]
        val (scope, name) = when {
            person != null && team == null -> "person" to person
            team != null && person == null -> "team" to team
            else -> return null
        }
        return buildJsonObject {
            put("scope", scope)
            put("name", name)
            SETTINGS.forEach { (flag, field) ->
                flags[flag]?.let { put(field, if (flag in LIMITS) limit(it) else JsonPrimitive(it)) }
            }
        }
    }

    private fun limit(text: String): JsonPrimitive = when (text.trim()) {
        LIMIT_TAKEN_BACK -> JsonNull
        else -> text.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(text)
    }
}

private const val BUDGETS_PATH = "/api/server/budgets"

// What a limit's flag says to take the limit back.
private const val LIMIT_TAKEN_BACK = "none"

// The flags that name whose budget it is.
private val WHOSE = setOf(PERSON_FLAG, TEAM_FLAG)

// Each setting's flag, by the field of the daemon's request it fills.
private val SETTINGS = mapOf("--daily-usd" to "daily_usd", "--monthly-usd" to "monthly_usd", "--action" to "action")

private val LIMITS = setOf("--daily-usd", "--monthly-usd")
