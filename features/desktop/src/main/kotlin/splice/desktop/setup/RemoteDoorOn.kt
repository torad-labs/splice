// NEW: desktop-remote-door (docs/specs/door-network.md, decision 6). `splice desktop on --door <address>`: Claude
// (Splice), the isolated Desktop profile beside the person's regular Claude Desktop, put on another machine's door.
//
// The other machine is asked first, as `splice remote add` asks it (`GET <door>/launch`, then the door's model list),
// and one that can't be reached, refuses or answers no door is refused with its reason and nothing changed. Desktop
// takes an http gateway address on loopback alone, so the profile names this machine's relay beside its own door
// (RemoteDoorRelay) and keeps naming the credential helper, whose key opens that relay and nothing past it: the relay
// sends the other machine the fixed bearer `splice-lan` in its place, so no key of this machine's leaves it. The model
// list is the other door's own, written now, with discovery left on so Desktop follows that door at each launch.
package splice.desktop.setup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.server.RemoteAnswer
import splice.core.topology.DOOR_SEGMENT
import splice.core.wire.HttpStatus
import splice.desktop.record.DesktopRecords
import splice.desktop.record.DesktopRemoteDoor
import splice.share.server.ShareDirectory
import splice.share.server.SharedDoorLaunch
import splice.upstream.codemode.ProcessDispatchers

/** How another machine's door is asked, before Claude (Splice) is put on it. */
public interface RemoteDoorAsk {
    /** What [door] (`http://devbox.lan:3097/door`) launches a session with, or why it could not be had. */
    public suspend fun launch(door: String): RemoteAnswer<SharedDoorLaunch>

    /** The models [door] lists, as its `/v1/models` answered, or why they could not be had. */
    public suspend fun models(door: String): RemoteAnswer<JsonObject>
}

/** Another machine's door asked over the network, as `splice remote add` asks it (ShareDirectory). */
public class SharedRemoteDoors : RemoteDoorAsk {
    private val directory by lazy { ShareDirectory(ProcessDispatchers().io()) }

    override suspend fun launch(door: String): RemoteAnswer<SharedDoorLaunch> = directory.door(server(door))

    override suspend fun models(door: String): RemoteAnswer<JsonObject> = directory.doorModels(server(door))

    /** The machine [door] is the door of: the address without its `/door`. */
    private fun server(door: String): String = door.trimEnd('/').removeSuffix("/$DOOR_SEGMENT")
}

internal class RemoteDoorOn(
    private val records: DesktopRecords,
    private val app: DesktopAppMode,
    private val doors: RemoteDoorAsk,
    /** This machine's own door, beside which the relay answers. */
    private val door: String,
) {
    private val projection = RemoteDoorModels()

    /** Claude (Splice) put on [remote], starting on [model] where one is named; refused with nothing changed when
     *  [remote] is this machine's own door, Desktop's library can't take the profile, the other machine does not
     *  answer its door, or [model] is not among its models. */
    public suspend fun on(remote: String, model: String?): DesktopAct {
        refusal(remote)?.let { return it }
        val read = when (val asked = asked(remote)) {
            is RemoteAnswer.Refused -> return DesktopAct.Refused(HttpStatus.BAD_GATEWAY, asked.why)
            is RemoteAnswer.Had -> asked.value
        }
        val machine = read.launch.machine
        val models = projection.models(read.listed, model ?: read.launch.model)
        unlisted(machine, models, model)?.let { return it }
        val first = projection.first(models).orEmpty()
        val relay = app.relay(door)
        app.putInIsolated(relay)
        records.update { it.copy(on = true, replaced = null, remoteDoor = DesktopRemoteDoor(remote, machine)) }
        app.publishModels(relay, models)
        val why = when {
            model != null -> "--model"
            first == read.launch.model -> "the model $machine's sessions start on"
            else -> "the first model $machine lists"
        }
        return DesktopAct.Done(
            "Claude (Splice) gateway mode is on $machine's door at $remote. Open Claude (Splice) in Applications " +
                "(or `splice launch claude-desktop`; quit it first if it is open); your regular Claude Desktop stays " +
                "untouched",
            "$first ($why)",
        )
    }

    /** Why [remote] can't be put on before anything is asked of it: it is this machine's own door, or Desktop's
     *  library can't take the profile. */
    private fun refusal(remote: String): DesktopAct.Refused? = when {
        remote.trimEnd('/') == door.trimEnd('/') -> DesktopAct.Refused(HttpStatus.BAD_REQUEST, OWN_DOOR)
        else -> app.refusal(replaceDefault = false)?.let { DesktopAct.Refused(HttpStatus.CONFLICT, it) }
    }

    /** What [remote] launches a session with and the models it lists, or why either could not be had. */
    private suspend fun asked(remote: String): RemoteAnswer<RemoteDoorRead> = doors.launch(remote).then { launch ->
        when (val listed = doors.models(remote)) {
            is RemoteAnswer.Refused -> listed
            is RemoteAnswer.Had -> RemoteAnswer.Had(RemoteDoorRead(launch, listed.value))
        }
    }

    /** Why [models], the list of [machine]'s door, can't be Claude (Splice)'s: it is empty, or [model] is not in it. */
    private fun unlisted(machine: String, models: JsonArray, model: String?): DesktopAct.Refused? = when {
        projection.first(models) == null ->
            DesktopAct.Refused(HttpStatus.CONFLICT, "$machine's door serves no model yet; $SIGN_IN_THERE")
        model != null && !projection.lists(models, model) ->
            DesktopAct.Refused(HttpStatus.BAD_REQUEST, "$model is not in $machine's door; $LISTED_THERE")
        else -> null
    }
}

/** What another machine's door answered before Claude (Splice) is put on it: its [launch], and the models it
 *  [listed]. */
private data class RemoteDoorRead(val launch: SharedDoorLaunch, val listed: JsonObject)

// What `on --door` is refused with when the address is this machine's own door.
private const val OWN_DOOR = "that address is this machine's own door; run `splice desktop on` without --door"

// How a machine whose door serves no model gets one.
private const val SIGN_IN_THERE = "sign an account in there with `splice console`"

// Where the models another machine's door serves are listed.
private const val LISTED_THERE = "`splice share status` there lists the models it serves"
