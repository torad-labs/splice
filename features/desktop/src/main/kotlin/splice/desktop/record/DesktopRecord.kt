// NEW: desktop-door (docs/specs/desktop-door.md, decisions 4 and 7). The door's own record in splice's state folder:
// whether Desktop is on, the default model, the window Desktop is told, what an older splice's `on` replaced in the
// settings file until it is put back, the last turn sent through the door, and (desktop-full) splice's configuration in
// Claude Desktop's library, which `on` puts in and `off` takes out, and what the door has seen of Desktop since; kept as
// one of splice's state records (StateRecords).
package splice.desktop.record

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.util.LogSink
import splice.storage.io.FileStateRecords
import java.nio.file.Path
import java.time.Instant

/** The last turn sent through the door: when, which session, the head, the model it asked for and the model it was
 *  sent to the head as. Recorded as it is sent, so it says nothing of how the turn ended. */
@Serializable
public data class DesktopLastTurn(
    public val at: String,
    @SerialName("session_id") val sessionId: String?,
    public val head: String,
    @SerialName("model_asked") val modelAsked: String,
    public val model: String,
)

@Serializable
public data class DesktopRecord(
    public val on: Boolean = false,
    /** The selector a session starts on: `--model`, or the one chosen the last time. */
    @SerialName("default_model") val defaultModel: String? = null,
    /** What an older splice's `on` replaced in the settings file, until it is put back (withoutDoor). */
    public val replaced: JsonObject? = null,
    @SerialName("last_turn") val lastTurn: DesktopLastTurn? = null,
    /** desktop-full: the id of splice's configuration in Claude Desktop's library, made at the first `on` and kept for
     *  every later one. */
    @SerialName("app_id") val appId: String? = null,
    /** What putting splice's configuration in replaced, while it is in the library; null while it is not. A record
     *  that says on with none is the door an older splice opened through Desktop's environment store. */
    @SerialName("app_library") val appLibrary: DesktopAppRecord? = null,
    /** When splice last wrote or removed its configuration in Desktop's library: Desktop reads it only at launch. */
    @SerialName("config_written_at") val configWrittenAt: String? = null,
    /** The revision of that configuration, which every request of a Desktop that loaded it carries
     *  ([CONFIG_REVISION_HEADER]); null while the configuration in place names none. */
    @SerialName("config_revision") val configRevision: String? = null,
    /** The policy keys put back to splice's default that some Desktop's configuration could not be given yet, tried
     *  again at every publication until each one has them. */
    @SerialName("policy_resets") val policyResets: Set<String> = emptySet(),
    /** Whether some Desktop's configuration could not be given a policy change yet: the publication that gives it that
     *  one writes a new [configRevision], for Desktop to be reopened on. */
    @SerialName("policy_owed") val policyOwed: Boolean = false,
    /** The last time a request came from a Desktop that had loaded [configRevision] and had not been seen since it was
     *  written: a turn, a count or a discovery. */
    @SerialName("app_seen_at") val appSeenAt: String? = null,
    /** The rows the door answered Desktop's last app-mode discovery with, kept across daemon restarts. */
    @SerialName("picker_read") val pickerRead: DesktopPickerRead? = null,
    /** The MCP servers in Desktop's `claude_desktop_config.json` when it last started, by name: it reads that file
     *  only then. Null while no start has been seen. */
    @SerialName("mcp_read") val mcpRead: Set<String>? = null,
    /** desktop-remote-door (door-network, decision 6): the other machine's door Claude (Splice) runs on, set by
     *  `splice desktop on --door` and reached through this machine's relay beside its own door; null while it runs on
     *  this machine's own door, which every other `on` puts it back on. */
    @SerialName("remote_door") val remoteDoor: DesktopRemoteDoor? = null,
) {
    /** Whether Desktop is on with nothing of splice's in the regular app's library: on through a profile beside it
     *  (Claude (Splice)) or an older splice's environment-store door, and never through the regular app's own. */
    public fun onBeside(): Boolean = on && appLibrary == null

    /** Whether Desktop has been reopened since splice last changed its configuration, which it reads only at launch: a
     *  request came from one that had loaded that change (DesktopCaller.appSeen). */
    public fun seenSinceWritten(): Boolean {
        val seen = appSeenAt ?: return false
        val written = configWrittenAt ?: return true
        return !Instant.parse(seen).isBefore(Instant.parse(written))
    }
}

/** The header every request of Desktop's carries beside the app-mode one, naming the revision of splice's configuration
 *  that Desktop loaded at its launch. */
internal const val CONFIG_REVISION_HEADER: String = "x-splice-desktop-config"

/** Another machine's door: its address (`http://devbox.lan:3097/door`) and the name that machine gives itself. */
@Serializable
public data class DesktopRemoteDoor(public val url: String, public val machine: String)

/** The picker Desktop last read: when, and each row's id and label, in order. */
@Serializable
public data class DesktopPickerRead(public val at: String, public val rows: List<DesktopPickerRow>)

/** One picker row as Desktop read it. */
@Serializable
public data class DesktopPickerRow(public val id: String, public val label: String)

/** What putting splice's configuration in Desktop's library replaced (DesktopAppLibrary): the configuration it applied
 *  before, `_meta.json` as it was (null when there was none), whether splice made the library folder, the latest
 *  displaced `hybridPointer` (if any), and raw pre-repair snapshots when legacy `splice-side-by-side` was retired. */
@Serializable
public data class DesktopAppRecord(
    @SerialName("replaced_applied") val replacedApplied: String? = null,
    @SerialName("meta_before") val metaBefore: String? = null,
    @SerialName("made_library") val madeLibrary: Boolean = false,
    @SerialName("replaced_hybrid") val replacedHybrid: JsonElement? = null,
    @SerialName("replaced_hybrid_captured") val replacedHybridCaptured: Boolean = false,
    @SerialName("raw_meta_before_legacy_repair") val rawMetaBeforeLegacyRepair: String? = null,
    @SerialName("raw_legacy_config_before_repair") val rawLegacyConfigBeforeRepair: String? = null,
)

/** Desktop's record, in splice's state folder. */
public class DesktopRecords(file: Path, log: LogSink) :
    FileStateRecords<DesktopRecord>(file, DesktopRecord.serializer(), DesktopRecord(), "desktop", log, shared = true)
