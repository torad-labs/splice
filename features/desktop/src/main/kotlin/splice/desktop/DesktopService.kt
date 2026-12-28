// NEW: desktop-door (docs/specs/desktop-door.md, decision 4). What the control plane's routes reach of Claude
// Desktop's door once the daemon has opened it: the door, its switch, and what `splice desktop` says; and
// (docs/specs/door-default.md) the terminal's lane on the same door and what `splice claude` says.
package splice.desktop

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.json.SpliceJson
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.LineupJson
import splice.desktop.lane.ClaudeLane
import splice.desktop.lane.DOOR_LANE
import splice.desktop.record.DesktopPickerRow
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopFeatures
import splice.desktop.setup.DesktopMode
import splice.desktop.setup.DesktopSwitch
import splice.desktop.steer.DesktopSteer
import splice.models.catalog.ProviderCatalog

/** The door, its switch, the terminal's lane, and what `splice desktop` and `splice claude` say, for the routes. */
public class DesktopService(
    public val door: DesktopDoor,
    public val switch: DesktopSwitch,
    public val claude: ClaudeLane,
    /** The relay Claude (Splice) reaches another machine's door through (desktop-remote-door). */
    public val remote: RemoteDoorRelay,
    private val providers: DesktopProviders,
    private val records: DesktopRecords,
    public val steer: DesktopSteer? = null,
) {
    private val lineupJson = LineupJson()

    /** What `splice desktop --json` says: whether Desktop is on, the door, the default model, the lineup, each provider
     *  left out with the reason, each of Desktop's features in each mode, and the last turn through the door. */
    public suspend fun state(): JsonObject {
        val lineup = providers.lineup()
        val record = records.get()
        return buildJsonObject {
            val catalog = DoorCatalog(lineup)
            val default = switch.defaultOf(lineup)
            val mode = switch.app.mode()
            put("on", record.on)
            val other = switch.app.other(record)
            put("mode", mode.wire)
            put("mode_said", switch.app.said(record))
            put("other", other)
            put("relaunched", switch.app.relaunched(record))
            put("door", switch.door)
            // desktop-remote-door: the other machine's door Claude (Splice) runs on, or null on this one's own.
            val remote = record.remoteDoor
            if (remote == null) {
                put("remote_door", JsonNull)
            } else {
                putJsonObject("remote_door") {
                    put("url", remote.url)
                    put("machine", remote.machine)
                }
            }
            put("default_model", default)
            put("models", catalog.desktopJson())
            // What Desktop's picker holds, and whether it is still what the door would list now: Desktop discovers
            // models only at launch, so a sign-in or an added provider reaches it at the next one.
            val picker = catalog.desktopRead(default)
            val gatewayMode = mode == DesktopMode.APP || mode == DesktopMode.SIDE_BY_SIDE
            put("picker", pickerJson(picker))
            // On another machine's door Desktop reads that door's list, which this one does not see.
            val current = record.pickerRead?.rows?.let { it == picker }
            put("picker_current", current?.takeIf { gatewayMode && remote == null })
            // The MCP servers its chats and projects have, and whether the app open now has read them.
            val servers = switch.app.servers(record)
            put("mcp_servers", servers?.names?.let { names -> JsonArray(names.map(::JsonPrimitive)) } ?: JsonNull)
            put("mcp_servers_loaded", servers?.loaded)
            put("left_out", lineupJson.leftOut(lineup.leftOut))
            // Each of Desktop's backend-dependent features in each mode, working or why not (df-features).
            put("features", DesktopFeatures(lineup).json())
            val last = record.lastTurn
            if (last == null) {
                put("last_turn", JsonNull)
            } else {
                putJsonObject("last_turn") {
                    put("at", last.at)
                    put("session_id", last.sessionId)
                    put("provider", last.head)
                    put("model_asked", last.modelAsked)
                    put("model", last.model)
                }
            }
        }
    }

    /** What `splice claude --json` says: the lane, the Splice gateway's address and the window every session on it
     *  holds (head-catalog: every old command of an earlier release starts on it, on either lane), and on the door the
     *  model a session starts on and why, the gateway's models and the providers left out with the reason. Off the
     *  door: the gateway's models and the providers left out, less `claude`'s, whose models are Claude's. */
    public suspend fun claudeState(): JsonObject {
        val lane = claude.lane()
        val lineup = providers.lineup()
        if (lane != DOOR_LANE) {
            return buildJsonObject {
                put("lane", lane)
                put("door", claude.door)
                put("window", claude.window(lineup))
                put("models", DoorCatalog(lineup).pickerJson())
                put("left_out", lineupJson.leftOut(lineup.leftOut.filterNot { it.forwardsClientAuth }))
                put("providers", lineupJson.providers(lineup))
            }
        }
        val (starting, why) = claude.starting(lineup)
        return buildJsonObject {
            put("lane", lane)
            put("door", claude.door)
            put("window", claude.window(lineup))
            put("default_model", starting)
            put("default_from", why)
            put("models", DoorCatalog(lineup).pickerJson())
            put("left_out", lineupJson.leftOut(lineup.leftOut))
            put("providers", lineupJson.providers(lineup))
            claude.login.theirs()?.let { put("own_login", it.toString()) }
        }
    }

    /** The model catalog published last, as `model-catalog.json` holds it, for `/api/models`, once the providers signed
     *  in now are checked against it as every list the door gives is (DesktopProviders.catalog). */
    public suspend fun catalog(): JsonObject =
        SpliceJson.sparseTree.encodeToJsonElement(ProviderCatalog.serializer(), providers.catalog()).jsonObject

    /** Live door lineup for gateway administration routes. */
    public suspend fun lineup(): DesktopLineup = providers.lineup()

    /** Current persisted Desktop state record. */
    public fun desktopRecord(): splice.desktop.record.DesktopRecord = records.get()

    /** Desktop's picker rows, each `{id, label}`, in order. */
    private fun pickerJson(rows: List<DesktopPickerRow>): JsonArray = buildJsonArray {
        rows.forEach { row ->
            addJsonObject {
                put("id", row.id)
                put("label", row.label)
            }
        }
    }
}
