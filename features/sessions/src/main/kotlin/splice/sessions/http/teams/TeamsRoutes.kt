// NEW: V4-131, FEATURES.md 4.13, 6 and 6.1 — the team routes. The read is SPLIT (6.1): there is no
// GET /api/teams/{id}; the board composes from GET /api/teams, /api/sessions (whose rows carry the
// bound team id) and the day-scoped panels (TeamReads).
//
//   GET  /api/teams                              {teams: Team[]}, archived included
//   PUT  /api/teams                              create one team under an Idempotency-Key header;
//                                                the daemon mints the id (201), a repeated key answers
//                                                the team it already made (200), and a repeated
//                                                key with a different body is refused (409)
//   PUT  /api/teams/{id}                         replace one team's composition (6.1: id in the path)
//   PUT  /api/teams/{id}/sessions                {bindings: {<slot id>: <session id> | null}}
//   PUT  /api/teams/{id}/slots/{slot}/instructions  {instructions: string | null}
//   POST /api/teams/{id}/archive                 sets the flag; nothing is ever deleted
//   POST /api/teams/{id}/restore                 clears it, so its members start again
//   GET  /api/teams/{id}/economics               lifetime turns, tokens and dollars per slot
//   and TeamReads' chat and activity, each for ?day= (a UTC date) or ?from=&to= (the caller's day).
//
// ECONOMICS joins perf rows by session id (the short session tag on older rows), over EVERY session
// a slot ever held (TeamSlot.sessionsHistory): a rebind must not erase a slot's past cost, which is
// the "never on the live registry" rule of 4.13. A gateway session can change providers mid-session.
// Rows without a session are left out; the oldest turn the perf files
// still hold is named, because the files rotate and a lifetime total reaches only as far back as they
// do. The lifetime starts at the team's creation (TeamsEconomics.tally), and an archived generation
// that ended before it is not opened, so the named oldest can be that generation's rotation second:
// an upper bound on what the files hold, which is all "reaches back past the team" needs. Dollars use
// the SessionCost arithmetic per row against the head's own catalog. A slot with a turn no rate card
// priced carries the priced turns' sum, with its priced_moved_turns beside it, and is null only when none
// of its turns was priced (V4-264: one unpriced haiku call left a lead with no figure at all).
//
// UNWIRED IS NOT EMPTY: no team store answers 503 naming it. An unknown team is 404; a refused write
// or an unreadable body is 400 naming why.
//
// V4-160 (concentration, 2026-09-18): the economics moved verbatim to TeamsEconomics.kt, the day-scoped
// reads to TeamsReads.kt, and the members and edges to TeamsEdges.kt.
package splice.sessions.http.teams

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.Cancellables
import splice.core.util.WallClock
import splice.http.JsonReply
import splice.sessions.http.ActivitySource
import splice.sessions.http.ProjectAt
import splice.sessions.http.ProjectLookup
import splice.sessions.http.ProjectOf
import splice.sessions.projects.SessionHead
import splice.sessions.projects.SessionProjectOf
import splice.sessions.projects.TeamProjects
import splice.sessions.registry.SessionSource
import splice.sessions.teams.Team
import splice.sessions.teams.TeamKeyConflict
import splice.sessions.teams.TeamRefusal
import splice.sessions.teams.TeamStore
import java.io.IOException

internal const val TEAMS_UNWIRED = "the team store is not wired into this control plane"
internal const val KEY_REQUIRED =
    "PUT /api/teams needs an Idempotency-Key header, so a retried create cannot make a second team"

/** The daemon's team store, read per request because ControlPlane assigns it after construction. */
public fun interface TeamSource {
    public operator fun invoke(): TeamStore?
}

/** The gateway's books by storage key, restricted to the team's session ids and legacy tags. */
public fun interface TeamGatewayBooks {
    public operator fun invoke(sessions: Set<String>): Map<String, SessionHead>
}

@Serializable
private data class BindBody(val bindings: Map<String, String?> = emptyMap())

/** The field has no default: null clears a slot's instructions, so a body that leaves it out is refused. */
@Serializable
private data class InstructionsBody(val instructions: String?)

public class TeamsRoutes(
    private val teams: TeamSource,
    private val heads: Map<String, SessionHead>,
    registry: SessionSource?,
    activity: ActivitySource,
    texts: SentTextSource,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    lookup: ProjectLookup = ProjectLookup(ProjectOf { null }, ProjectAt { null }),
    private val gateway: TeamGatewayBooks? = null,
) {
    private val projects = TeamProjects(
        lookup.at,
        SessionProjectOf { id -> registry?.read()?.firstOrNull { it.sessionId == id }?.let { lookup.of(it) } },
    )

    /** GET /api/teams/{id}/chat?day= and activity?day=. */
    public val reads: TeamReads = TeamReads(teams, registry, activity, texts, clock)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    public fun list(): JsonReply = withStore { store ->
        // a teams.json that does not parse is said, never listed as no teams
        store.unreadable()?.let { return refuse(HttpStatusCode.InternalServerError, it) }
        JsonReply(HttpStatusCode.OK, teamsJson(store.teams()))
    }

    /** PUT /api/teams: a new team under [key] (the Idempotency-Key header). A body that names an id is
     *  refused toward the path form; a key already used answers its team with 200, not a second team. */
    public fun create(body: String, key: String?): JsonReply {
        var fresh = false
        val reply = write { store ->
            val team = json.decodeFromString(Team.serializer(), body)
            if (team.id.isNotEmpty()) {
                throw TeamRefusal("a new team takes no id; PUT /api/teams/${team.id} replaces one")
            }
            val (made, created) = store.create(team, key ?: throw TeamRefusal(KEY_REQUIRED))
            fresh = created
            made
        }
        return if (fresh) reply.copy(status = HttpStatusCode.Created) else reply
    }

    /** PUT /api/teams/{id}: the path names the team, whatever the body says. */
    public fun replace(id: String, body: String): JsonReply = write { store ->
        store.team(id) ?: throw TeamRefusal("$NO_SUCH_TEAM$id")
        val team = json.decodeFromString(Team.serializer(), body)
        store.upsert(team.copy(id = id, idempotencyKey = null, createFingerprint = null))
    }

    public fun bind(id: String, body: String): JsonReply = write { store ->
        store.bind(id, json.decodeFromString(BindBody.serializer(), body).bindings)
    }

    public fun instruct(id: String, slot: String, body: String): JsonReply = write { store ->
        store.instruct(id, slot, json.decodeFromString(InstructionsBody.serializer(), body).instructions)
    }

    public fun archive(id: String): JsonReply = write { store -> store.archive(id) }

    public fun restore(id: String): JsonReply = write { store -> store.archive(id, archived = false) }

    public fun economics(id: String): JsonReply = withStore { store ->
        store.unreadable()?.let { return refuse(HttpStatusCode.InternalServerError, it) }
        val team = store.team(id) ?: return refuse(HttpStatusCode.NotFound, "no such team: $id")
        JsonReply(HttpStatusCode.OK, TeamEconomics(team, heads, clock()).json(gateway).toString())
    }

    /** A write answering the saved team: a refusal or an unreadable body is a 400 naming why, an
     *  unknown team (the store's refusal, prefixed [NO_SUCH_TEAM]) a 404, a reused create key with a
     *  different body a 409, and a failed disk write a 500. */
    private inline fun write(block: (TeamStore) -> Team): JsonReply =
        withStore { store ->
            Cancellables.runCatchingCancellable { block(store) }.fold(
                onSuccess = { JsonReply(HttpStatusCode.OK, teamJson(it).toString()) },
                onFailure = { failure ->
                    val status = when {
                        failure is IOException -> HttpStatusCode.InternalServerError
                        failure is TeamKeyConflict -> HttpStatusCode.Conflict
                        failure.message.orEmpty().startsWith(NO_SUCH_TEAM) -> HttpStatusCode.NotFound
                        else -> HttpStatusCode.BadRequest
                    }
                    val said = failure.message ?: "the team write failed with no reason given"
                    refuse(status, said, (failure as? TeamRefusal)?.code?.wire)
                },
            )
        }

    private fun teamJson(team: Team): JsonObject =
        projects.on(team, json.encodeToJsonElement(Team.serializer(), team) as JsonObject)

    private fun teamsJson(all: List<Team>): String =
        buildJsonObject { put("teams", JsonArray(all.map(::teamJson))) }.toString()

    private inline fun withStore(block: (TeamStore) -> JsonReply): JsonReply {
        val store = teams() ?: return refuse(HttpStatusCode.ServiceUnavailable, TEAMS_UNWIRED)
        return block(store)
    }

    private fun refuse(status: HttpStatusCode, message: String, code: String? = null) = JsonReply(
        status,
        buildJsonObject {
            put("error", message)
            // The refusal by name, beside its sentence, where the Teams page words it on its own.
            code?.let { put("code", it) }
        }.toString(),
    )
}

/** TeamStore's refusal prefix for an unknown team id, which the routes answer 404. */
internal const val NO_SUCH_TEAM = "no such team: "
