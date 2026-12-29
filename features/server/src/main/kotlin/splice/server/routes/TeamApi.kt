// NEW: server mode (docs/specs/server-mode.md, F12). The server's operation on one team's settings, as `splice server
// team set <team> --commands a,b` asks it through the control plane: the commands the team's people may use, each one
// a command this server serves. It holds from each of its people's next turn, for everyone on the team whose own
// setting does not say otherwise, until it is set again or taken back, which lets them use every command.
package splice.server.routes

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.server.audit.CONTROL_ACTOR
import splice.server.audit.ServerAudit
import splice.server.profile.ServerPeople
import splice.server.profile.TeamSettings
import splice.server.state.ServerStateWrite

public class TeamApi(
    private val people: ServerPeople,
    private val log: LogSink,
    /** `[server] commands`, the commands a team may be let use. */
    served: List<String>,
    private val audit: ServerAudit? = null,
) {
    private val commandNames = CommandNames(served)

    /** Sets `{"commands": [names]}` for [team], or takes its commands back with `{"commands": null}`, and answers
     *  `{"team", "commands"}` as they now stand. */
    public suspend fun set(team: String, body: JsonObject?, actor: String = CONTROL_ACTOR): ServerAnswer {
        val name = TeamName(team).read()?.takeIf(String::isNotEmpty)
            ?: return refused("the team must be a name, as in core")
        val asked = body?.get(COMMANDS_FIELD) ?: return refused("name the team's commands, as in [\"claude-x\"]")
        val read = if (asked is JsonNull) null else commandNames.read(asked, everyAllowed = false)
        if (read is GrantReading.Refused) return refused(read.why)
        val names = (read as? GrantReading.Granted)?.grant?.names
        val now = people.setTeam(name, TeamSettings(commands = names)) ?: return ServerStateWrite.retired
        log("[server] settings of team ${LogSafe.str(name)} changed\n")
        val reply = buildJsonObject {
            put(TEAM, name)
            put(COMMANDS_FIELD, now.commands?.let { JsonArray(it.map(::JsonPrimitive)) } ?: JsonNull)
        }
        audit?.record(actor, "team.set", name, reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    private fun refused(why: String): ServerAnswer = ServerAnswer.Refused(HttpStatusCode.BadRequest, why)
}

/** A team's name as a request [given] it, wherever a team is named: a person's settings or the team's own. */
internal class TeamName(private val given: String) {
    /** The name without the space around it, "" when there is none; null when it holds a control character. */
    fun read(): String? = given.trim().takeIf { it.none(Char::isISOControl) }
}

// The field every team answer names its team in.
private const val TEAM = "team"
