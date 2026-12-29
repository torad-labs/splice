// NEW: door-default (docs/specs/door-default.md, decision 3). Claude Desktop as a caller of the door
// (docs/specs/desktop-door.md, desktop-full.md): its desktop key, its switch (`splice desktop on` and `off`), its own
// default model, and what the door has seen of it, kept for `splice desktop`: the last turn, when a request last came
// from a Desktop that had loaded the configuration splice wrote last (which says whether Desktop has been reopened
// since), the rows its last discovery was answered with (which say whether the picker changed since) and the MCP
// servers its file held then (which say whether those did).
package splice.desktop

import splice.core.storage.RecordChange
import splice.core.turn.DESKTOP_DOOR
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClockIso
import splice.desktop.catalog.DesktopLineup
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopLastTurn
import splice.desktop.record.DesktopPickerRead
import splice.desktop.record.DesktopPickerRow
import splice.desktop.record.DesktopRecord
import splice.desktop.record.DesktopRecords
import splice.http.RefusalVoice
import java.time.Instant

/** The MCP servers in the file of the Desktop on the gateway now, by name; null when none is on it. */
public fun interface DesktopServersRead {
    public operator fun invoke(): Set<String>?
}

public class DesktopCaller(
    private val key: DesktopKey,
    private val records: DesktopRecords,
    private val log: LogSink,
    private val now: WallClockIso = WallClockIso { Instant.now().toString() },
    private val servers: DesktopServersRead = DesktopServersRead { null },
) : DoorCaller(RefusalVoice(DESKTOP_ERROR_PREFIX), DESKTOP_DOOR) {
    override fun presents(header: String?): Boolean = key.matchesBearer(header)

    override fun closed(): String? = OFF.takeUnless { records.get().on }

    override fun default(lineup: DesktopLineup): String? = records.get().defaultModel

    override val noHead: String = "no provider is in the door; `splice desktop` says why"

    override val notInDoor: String = "is not in the door; `splice desktop` lists the models it serves"

    // Desktop's picker is the door's own list (DoorCatalog), Claude's models under their own ids, so a Claude id it
    // sends is a model picked from that list: it runs where a provider serves it, as the terminal's `claude` does, and
    // Claude Code's own side calls still run the small tier.
    override val runsNamedModels: Boolean = true

    /** The last door turn, kept for `splice desktop`. */
    override fun sending(turn: DesktopLastTurn): Unit = kept("the last door turn") { it.copy(lastTurn = turn) }

    override fun asked(ask: DoorAsk) {
        if (ask.appMode) appSeen(ask.appRevision)
    }

    /** A request of Desktop's app mode came, here or at the relay to another machine's door (RemoteDoorRelay), from a
     *  Desktop that loaded the [revision] of splice's configuration. Only the revision splice wrote last says Desktop
     *  has been reopened since: the Desktop that was open before goes on sending the one it loaded. Recorded once
     *  after each change, so a turn writes nothing while the record already says so. Read again as it is recorded: a
     *  configuration splice wrote in between is not the one this request came from. */
    public fun appSeen(revision: String?) {
        if (!newlySeen(records.get(), revision)) return
        kept("Claude Desktop's request") { if (newlySeen(it, revision)) it.copy(appSeenAt = now()) else it }
    }

    private fun newlySeen(record: DesktopRecord, revision: String?): Boolean =
        !record.seenSinceWritten() && revision == record.configRevision

    /** An app-mode discovery, which Desktop makes once as it starts, answered with [rows]: what its picker now lists,
     *  beside the MCP servers it has just read from its file. */
    override fun discovered(rows: List<DesktopPickerRow>, revision: String?) {
        appSeen(revision)
        val started = servers()
        val before = records.get()
        if (before.pickerRead?.rows != rows) {
            kept("the picker Claude Desktop read") { it.copy(pickerRead = DesktopPickerRead(now(), rows)) }
        }
        if (before.mcpRead != started) kept("the MCP servers Claude Desktop read") { it.copy(mcpRead = started) }
    }

    /** [change] kept in the record. A record the disk refuses is said in the log, and the request goes on: what it is
     *  for is the answer, not the record of it. */
    private fun kept(what: String, change: RecordChange<DesktopRecord>) {
        Cancellables.runCatchingCancellable { records.update(change) }.onFailure { failure ->
            log("[desktop] $what was not recorded: ${SafeFailureText.render(failure)}\n")
        }
    }
}

// What a request of Desktop's is told while the door is off.
private const val OFF = "the door is off; `splice desktop on` sets Claude Desktop up on splice"
