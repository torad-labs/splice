// NEW: server mode (docs/specs/server-mode.md, F3, F4, F5 and F12). The server's operation on one person's own
// settings, as the CLI asks it through the control plane: their caps (in flight, a minute's turns and a minute's
// tokens), the upstream they prefer, the team they are on, and the commands they may use. Each is validated here,
// whichever door asked, and holds from the person's next turn, until it is set again or taken back.
package splice.server.routes

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import splice.core.topology.identity.ServerOwnerIds
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.server.audit.CONTROL_ACTOR
import splice.server.audit.ServerAudit
import splice.server.profile.PersonSettings
import splice.server.profile.ServerPeople
import splice.server.relay.UpstreamApi
import splice.server.state.ServerStateWrite

public class PersonApi(
    private val people: ServerPeople,
    private val log: LogSink,
    private val upstreams: UpstreamApi,
    /** `[server] commands`, the commands a person may be let use (F12). */
    served: List<String>,
    private val audit: ServerAudit? = null,
) {
    private val commandNames = CommandNames(served)

    /** Sets what `{"inflight"?: N, "rpm"?: N, "tpm"?: N, "upstream"?: name, "team"?: name, "commands"?: "all"|[names]}`
     *  names for [person] and answers their settings as they now stand. An in-flight or per-minute cap is 0 (no cap) or
     *  more, and a token cap a whole number above 0; an upstream is one this server's providers list, or "" for no
     *  preference; a team is any name, or "" for none of their own; commands are "all" or some of the commands this
     *  server serves. A null takes the setting back: it is again the server's, or the team's, to say. */
    public suspend fun set(person: String, body: JsonObject?, actor: String = CONTROL_ACTOR): ServerAnswer {
        val who = ServerOwnerIds.read(person)
            ?: return refused("person must be an email or a plain owner ID such as docs-bot")
        val asked = body.orEmpty()
        val grant = given(asked, COMMANDS_FIELD)?.let { commandNames.read(it, everyAllowed = true) }
        val read = PersonSettings(
            cap(asked[INFLIGHT_FIELD]),
            cap(asked[RPM_FIELD]),
            cap(asked[TPM_FIELD])?.takeIf { it > 0 },
            name(asked[UPSTREAM_FIELD]),
            name(asked[TEAM_FIELD])?.let { TeamName(it).read() },
            (grant as? GrantReading.Granted)?.grant,
        )
        val why = (grant as? GrantReading.Refused)?.why ?: whyNot(asked, read)
        if (why != null) return refused(why)
        val now = people.set(who) { had -> changed(had, read, asked.keys) } ?: return ServerStateWrite.retired
        return confirmed(who, now, actor)
    }

    /** The settings a person [had] with each one [asked] names as the request gave it, null where it took it back. */
    private fun changed(had: PersonSettings, read: PersonSettings, asked: Set<String>): PersonSettings = PersonSettings(
        if (INFLIGHT_FIELD in asked) read.inflight else had.inflight,
        if (RPM_FIELD in asked) read.rpm else had.rpm,
        if (TPM_FIELD in asked) read.tpm else had.tpm,
        if (UPSTREAM_FIELD in asked) read.upstream else had.upstream,
        if (TEAM_FIELD in asked) read.team else had.team,
        if (COMMANDS_FIELD in asked) read.commands else had.commands,
    )

    private suspend fun confirmed(who: String, now: PersonSettings, actor: String): ServerAnswer {
        log("[server] settings of ${LogSafe.str(who)} changed\n")
        val reply = buildJsonObject {
            put(PERSON, who)
            put(INFLIGHT_FIELD, now.inflight)
            put(RPM_FIELD, now.rpm)
            put(TPM_FIELD, now.tpm)
            put(UPSTREAM_FIELD, now.preferred)
            put(TEAM_FIELD, now.ownTeam)
            put(COMMANDS_FIELD, now.commands?.let(::said) ?: JsonNull)
        }
        audit?.record(actor, "person.set", who, reply)
        return ServerAnswer.Done(HttpStatusCode.OK, reply)
    }

    /** Why the settings [asked] cannot be set as they were [read]: nothing named, a cap or a team that is none, or no
     *  such upstream; null when they can. */
    private fun whyNot(asked: Map<String, JsonElement>, read: PersonSettings): String? = when {
        SETTINGS.none { it in asked } -> "name at least one setting: inflight, rpm, tpm, upstream, team or commands"
        unread(asked, INFLIGHT_FIELD, read.inflight != null) || unread(asked, RPM_FIELD, read.rpm != null) ->
            "inflight and rpm must each be a whole number, 0 (no cap) or more"
        unread(asked, TPM_FIELD, read.tpm != null) -> "tpm must be a whole number of tokens a minute, 1 or more"
        unread(asked, TEAM_FIELD, read.team != null) -> "team must be a name, or \"\" for none of their own"
        given(asked, UPSTREAM_FIELD) != null -> notAnUpstream(read.upstream)
        else -> null
    }

    /** Whether [asked] gives [field] a value that was not [read] as one. */
    private fun unread(asked: Map<String, JsonElement>, field: String, read: Boolean): Boolean =
        given(asked, field) != null && !read

    /** The value [asked] gives [field]; null when it names none, or takes the setting back. */
    private fun given(asked: Map<String, JsonElement>, field: String): JsonElement? =
        asked[field].takeUnless { it is JsonNull }

    private fun cap(value: JsonElement?): Int? =
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }

    private fun name(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    /** [grant] as an answer says it: "all", or the list of commands. */
    private fun said(grant: CommandGrant): JsonElement =
        if (grant.all) JsonPrimitive(ALL_COMMANDS) else JsonArray(grant.names.map(::JsonPrimitive))

    /** Why [name] is no upstream a person can prefer, or null when it is one, or "" (no preference). */
    private fun notAnUpstream(name: String?): String? {
        val known = upstreams.names()
        return when {
            name == null -> "upstream must be the name of an upstream, or \"\" for no preference"
            name.isEmpty() || name in known -> null
            known.isEmpty() -> "no provider of this server lists upstreams, so there is none to prefer"
            else -> "no upstream is named ${LogSafe.str(name)}; this server's are ${known.joinToString(", ")}"
        }
    }

    private fun refused(why: String): ServerAnswer = ServerAnswer.Refused(HttpStatusCode.BadRequest, why)
}

// The field a person's preferred upstream is set and answered in.
private const val UPSTREAM_FIELD = "upstream"

// The field a person's own team is set and answered in.
private const val TEAM_FIELD = "team"

// The fields a person's own caps are set and answered in.
private const val INFLIGHT_FIELD = "inflight"
private const val RPM_FIELD = "rpm"
private const val TPM_FIELD = "tpm"

private val SETTINGS =
    listOf(INFLIGHT_FIELD, RPM_FIELD, TPM_FIELD, UPSTREAM_FIELD, TEAM_FIELD, COMMANDS_FIELD)

/** The field a team's and a person's commands are set and answered in (F12). */
internal const val COMMANDS_FIELD: String = "commands"
