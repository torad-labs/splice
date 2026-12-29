// NEW: server mode (docs/specs/server-mode.md, F3, F4 and F12). What the operator set for one person with `splice
// server person set <email>`: their own in-flight, per-minute and token caps, which override the server's, the upstream
// their turns go to while it is healthy, the team they are on (F5), which their usage is reported under, and the
// commands they may use (F12); and what the operator set for a team with `splice server team set <team>`: the commands
// its people may use (F12). Kept in `<state>/server/people.json` and read at each turn, so a change holds from the
// person's next request.
package splice.server.profile

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import splice.core.topology.ServerTeams
import splice.server.routes.CommandGrant
import splice.storage.io.FileStateFile
import java.nio.file.Path

/** One person's own settings. A null leaves that setting to the server's; an in-flight or per-minute cap of 0 is no
 *  cap, and a token cap is above 0. [upstream] is the name of the server they prefer among a provider's upstreams,
 *  and "" once the operator took a preference back. [team] is the team they are on, over the one their email's
 *  domain is on, and "" once the operator took it back. [commands] are the commands they may use, over their team's. */
@Serializable
public data class PersonSettings(
    val inflight: Int? = null,
    val rpm: Int? = null,
    val tpm: Int? = null,
    val upstream: String? = null,
    val team: String? = null,
    val commands: CommandGrant? = null,
) {

    /** The upstream this person's turns go to while it is healthy, or null when they have none. */
    val preferred: String? get() = upstream?.takeIf(String::isNotEmpty)

    /** The team the operator put this person on, or null when they put them on none. */
    val ownTeam: String? get() = team?.takeIf(String::isNotEmpty)
}

/** What one change makes of the settings a person had: a setting it takes back is null again, the server's to say. */
public fun interface PersonChange {
    public fun to(had: PersonSettings): PersonSettings
}

/** One team's settings: the commands its people may use, or null when the operator set none for it. */
@Serializable
public data class TeamSettings(val commands: List<String>? = null)

/** What decides the commands a person may use: their own [commands], the [team] they are on and [teamCommands]. */
internal data class PersonStanding(val commands: CommandGrant?, val team: String?, val teamCommands: List<String>?)

@Serializable
internal data class PeopleFile(
    val people: Map<String, PersonSettings> = emptyMap(),
    val teams: Map<String, TeamSettings> = emptyMap(),
)

public class ServerPeople(
    /** `<state>/server/people.json`. Read here, once; a file that is there and cannot be read throws. */
    file: Path,
    private val io: CoroutineDispatcher,
) {
    private val store = FileStateFile(file, PeopleFile.serializer())
    private val mutation = Mutex()
    private var sealed = false

    @Volatile
    private var settings: PeopleFile = store.read() ?: PeopleFile()

    /** What the operator set for [person], or empty settings for an owner they have not configured. */
    public fun of(person: String): PersonSettings = settings.people[person] ?: PersonSettings()

    internal fun configured(person: String): Boolean = person in settings.people

    /** What the operator set for [team]; every setting null for a team never set. */
    public fun ofTeam(team: String): TeamSettings = settings.teams[team] ?: TeamSettings()

    /** The team [person] is on now: the one the operator set, else the one [teams] puts their domain on. */
    public fun team(person: String, teams: ServerTeams): String? = of(person).ownTeam ?: teams.ofDomain(person)

    /** [person]'s own commands, the team they are on and its commands, all as they stood at one moment: a change that
     *  moves a person to another team and sets their commands is read whole or not at all. */
    internal fun standing(person: String, teams: ServerTeams): PersonStanding {
        val now = settings
        val own = now.people[person] ?: PersonSettings()
        val team = own.ownTeam ?: teams.ofDomain(person)
        return PersonStanding(own.commands, team, team?.let { now.teams[it] }?.commands)
    }

    /** Makes [change] of [person]'s settings, or returns null when this worker has retired. */
    public suspend fun set(person: String, change: PersonChange): PersonSettings? = mutation.withLock {
        val now = change.to(of(person))
        now.takeIf { write(settings.copy(people = settings.people + (person to now))) }
    }

    /** Sets [team]'s settings to [now], or returns null when this worker has retired. */
    public suspend fun setTeam(team: String, now: TeamSettings): TeamSettings? = mutation.withLock {
        now.takeIf { write(settings.copy(teams = settings.teams + (team to now))) }
    }

    internal suspend fun sealForHandover() = mutation.withLock { sealed = true }

    private suspend fun write(next: PeopleFile): Boolean {
        if (sealed) return false
        // In force from where it is written: a caller cancelled on its way back leaves it to the next change.
        withContext(io) {
            store.write(next)
            settings = next
        }
        return true
    }
}
