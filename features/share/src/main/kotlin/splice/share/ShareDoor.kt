// NEW: door-network (docs/specs/door-network.md). The door, answered on the share listener as well as on loopback, so
// a machine on this one's LAN or tailnet runs plain `claude` on every model this machine serves, the way Claude Code
// runs on Bedrock: Claude Code's Mantle dialect at `<machine>:<port>/door`, where the model a request names picks the
// provider, on the accounts signed in here. The other machine holds no credential: it is admitted by where it is
// (LanAdmission), as every share request is, and its bearer is the fixed word every node sends.
//
//   GET  /door/launch                     what the other machine's `claude` launches with (SharedDoorLaunch)
//   POST /door/v1/messages[?beta=true]    a turn, run by the door as it runs the terminal's
//   POST /door/v1/messages/count_tokens   a count, the same way
//   GET  /door/v1/models                  the models it serves, listed as the door lists them, so another
//                                         machine's splice discovers them as it discovers any provider's
//
// The daemon that runs the door implements this; the share module only routes to it.
package splice.share

import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.Serializable

/** The door, as the share listener reaches it. */
public interface ShareDoor {
    /** What a launch of `claude` on another machine needs now, or null while the door is not open yet (the heads are
     *  still starting). Read at each launch, so a sign-in here reaches the next session there with no restart. */
    public suspend fun launch(): SharedDoorLaunch?

    /** A turn ([counting] false) or a count from another machine, answered as the door answers the terminal's. */
    public suspend fun answer(call: ApplicationCall, counting: Boolean)

    /** The models this machine's door serves, in Anthropic's /v1/models shape with each one's window and reasoning
     *  levels: what another machine's provider pointed at this door discovers. */
    public suspend fun models(call: ApplicationCall)
}

/** What a launch of `claude` on another machine is built from: the [machine] that serves it, the [window] its
 *  sessions declare, the selector a session starts on ([model], null with no account signed in) and the picker's
 *  [rows], in splice.toml's order of heads. A machine whose door lists its models ([listsModels]) is discovered by
 *  the session instead, as `claude` here discovers this machine's door; [rows] stay for a machine on a splice from
 *  before, which reads them and not the flag. */
@Serializable
public data class SharedDoorLaunch(
    val machine: String,
    val window: Long,
    val model: String? = null,
    val rows: List<SharedDoorRow> = emptyList(),
    /** #791: the client timeout a session there must outlive, the longest wall of that machine's providers; absent
     *  from a machine before it, and null while it has none. */
    val wallMs: Long? = null,
    /** This door answers `GET /door/v1/models` with each model's window and reasoning levels; false from a machine
     *  before it, whose session can only be handed [rows]. */
    val listsModels: Boolean = false,
)

/** One row of the picker: the selector a pick sends, the model's label, and the command its head runs as there. */
@Serializable
public data class SharedDoorRow(
    val model: String,
    val label: String,
    val command: String,
)

/** What a door whose heads are still starting says it is waiting for, after the machine's name: `splice remote add`
 *  tells it from a machine that has no door. */
public const val DOOR_STARTING: String = "opens once its heads are up"
