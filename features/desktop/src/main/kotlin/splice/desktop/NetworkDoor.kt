// NEW: door-network (docs/specs/door-network.md). The door as another machine reaches it through the share listener:
// `claude` there runs on every model this machine serves, on the accounts signed in here, as the terminal's `claude`
// does here. That machine holds no key: the share listener admits it by where it is (LanAdmission), so this caller is
// never told by a key, and the control port's door routes, which admit by key alone, never admit it. A call at the
// share listener that does present Desktop's key or the terminal's is answered as that caller (DesktopDoor.answerAs):
// the door is one, at either listener. Its sessions start on the model and declare the window the terminal's lane
// says, and a model of Anthropic's that a request names runs where a provider here serves it, as for the terminal. A
// turn's row reads as the terminal's: it is a `claude` session of this machine's door, wherever it was typed.
package splice.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import splice.client.desktop.DoorPickerRow
import splice.core.model.ModelServeWindows
import splice.core.model.ModelTierSuffix
import splice.core.turn.TERMINAL_DOOR
import splice.core.wire.HttpStatus
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.lane.ClaudeLane
import splice.http.JsonReply
import splice.http.RefusalVoice
import splice.share.server.DOOR_STARTING
import splice.share.server.ShareDoor
import splice.share.server.SharedDoorLaunch
import splice.share.server.SharedDoorRow

public class NetworkCaller(private val lane: ClaudeLane, machine: String) :
    DoorCaller(RefusalVoice(NETWORK_ERROR_PREFIX), TERMINAL_DOOR) {
    private val windows = NetworkDoorWindow()

    override fun presents(header: String?): Boolean = false

    override fun closed(): String? = null

    override fun default(lineup: DesktopLineup): String? = lane.starting(lineup).first

    override fun window(): Long? = lane.declared()

    override fun window(lineup: DesktopLineup): Long? =
        windows.of(lineup, lane.starting(lineup).first) ?: lane.declared()

    override val noHead: String =
        "no account is signed in on $machine, so no model is in its door; sign one in there with `splice console`"

    override val notInDoor: String = "is not in $machine's door; /model lists the models it serves"

    override val runsNamedModels: Boolean = true
}

/** The context window the shared door advertises for [lineup]: the starting model's window in the published catalog,
 *  falling back to its provider's serving window before the catalog has published, or null when no starting model is
 *  served yet. */
internal class NetworkDoorWindow {
    public fun of(lineup: DesktopLineup, starting: String?): Long? {
        val (provider, model) = starting?.let(lineup::findAny) ?: return null
        val id = ModelTierSuffix.strip(model.upstream)
        val published = lineup.catalog.models
            .firstOrNull { it.provider == provider.key && ModelTierSuffix.strip(it.id) == id }
            ?.contextWindow
            ?.takeIf { it > 0L }
        val served = ModelServeWindows.forRow(provider.catalog, model.upstream).takeIf { it > 0L }
        return if (ModelTierSuffix.isOneMillion(model.upstream)) {
            served ?: published
        } else {
            published ?: served
        }
    }
}

/** The door the share listener answers other machines with; open once the daemon's door is. */
public class NetworkDoor : ShareDoor {
    private val voice = RefusalVoice(NETWORK_ERROR_PREFIX)
    private val ids = GatewayModels()
    private val windows = NetworkDoorWindow()

    @Volatile
    private var opened: Opened? = null

    /** What the door answers another machine with: the [door], as [caller], over the terminal's [lane], whose picker
     *  [rows] are the terminal's, on [machine]. */
    public fun open(door: DesktopDoor, caller: NetworkCaller, lane: ClaudeLane, rows: PickerRows, machine: String) {
        opened = Opened(door, caller, lane, rows, machine)
    }

    override suspend fun launch(): SharedDoorLaunch? {
        val open = opened ?: return null
        val lineup = open.lane.lineup()
        val rows = open.rows(lineup).map { SharedDoorRow(it.model, it.label, it.command) }
        val starting = open.lane.starting(lineup).first
        val model = starting?.let { ids.idFor(lineup, it) }
        val window = windows.of(lineup, starting) ?: open.lane.window(lineup)
        return SharedDoorLaunch(open.machine, window, model, rows, lineup.clientWallMs())
    }

    override suspend fun answer(call: ApplicationCall, counting: Boolean) {
        val open = opened ?: return voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, NETWORK_DOOR_STARTING)
        open.door.answerAs(call, open.caller, counting)
    }

    /** The door's models as a team's door lists them (TeamDoor), from the lineup another machine's turns run on. */
    override suspend fun models(call: ApplicationCall) {
        val open = opened ?: return voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, NETWORK_DOOR_STARTING)
        JsonReply(HttpStatusCode.OK, DoorCatalog(open.lane.lineup()).discovery().toString()).send(call)
    }

    private data class Opened(
        val door: DesktopDoor,
        val caller: NetworkCaller,
        val lane: ClaudeLane,
        val rows: PickerRows,
        val machine: String,
    )
}

/** The picker's rows of [DesktopLineup], as the terminal's `claude` lists them. */
public fun interface PickerRows {
    public operator fun invoke(lineup: DesktopLineup): List<DoorPickerRow>
}

/** What every refusal the door answers another machine with starts with. */
internal const val NETWORK_ERROR_PREFIX: String = "splice door: "

// What another machine is told before this machine's door has opened.
private const val NETWORK_DOOR_STARTING = "this machine's door $DOOR_STARTING"
