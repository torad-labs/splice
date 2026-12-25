// NEW: server mode (docs/specs/server-mode.md, F12): `splice server team set <team> --commands a,b`, the commands a
// team's people may use, from each one's next turn, unless their own `person set --commands` says otherwise; `default`
// takes the team's commands back, which leaves its people every one. Whether each is a command the server serves is the
// daemon's to say, and an empty list is refused there too, by name.
package splice.server.command

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.VerbArgsParser
import splice.server.routes.COMMANDS_FIELD
internal class ServerTeamVerbs(private val ask: ControlAsk) {
    private val lines = ServerLines()

    /** `team set <team> --commands a,b|default`. */
    fun set(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf(COMMANDS_FLAG), emptySet()).parse(args)
        val team = parsed?.words?.singleOrNull()
        val commands = parsed?.values?.get(COMMANDS_FLAG)
        if (team == null || commands == null) return null
        val body = buildJsonObject { put(COMMANDS_FIELD, CommandsFlag().list(commands)) }
        return ask.managed(ControlRequest("PUT", "$TEAMS_PATH/${ask.segment(team)}", body)) { lines.team(it) }
    }
}

/** How `--commands` is sent: `all`, for a person, as itself, `default` as null, which takes the setting back, and
 *  anything else as the list its commas part. */
internal class CommandsFlag {
    fun list(text: String): JsonElement =
        if (text.trim() == DEFAULT) JsonNull else JsonArray(text.split(',').map(String::trim).map(::JsonPrimitive))

    fun personal(text: String): JsonElement = if (text.trim() == ALL) JsonPrimitive(ALL) else list(text)
}

internal const val COMMANDS_FLAG = "--commands"

/** What a flag says to take a setting back, so the server's or the team's holds again. */
internal const val DEFAULT: String = "default"
private const val ALL = "all"
private const val TEAMS_PATH = "/api/server/teams"
