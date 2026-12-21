// NEW: door-default (docs/specs/door-default.md, decisions 1 and 3). The terminal lane's record in splice's state
// folder: the lane a person chose for `claude` with `splice claude door` or `head` (none until they choose), the model
// they named with `--model`, and the window the terminal's sessions declare, fixed at its first use. Kept as one of
// splice's state records (StateRecords), so a choice holds across restarts and upgrades.
package splice.desktop.lane

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import splice.core.util.LogSink
import splice.storage.io.FileStateRecords
import java.nio.file.Path

@Serializable
public data class ClaudeLaneRecord(
    /** [DOOR_LANE] or [HEAD_LANE] once the person has chosen; null until then. */
    public val lane: String? = null,
    /** The selector named with `--model`, kept until another is named. */
    @SerialName("default_model") val defaultModel: String? = null,
    /** The window the terminal's sessions declare: every count the door reports to them is a share of it. */
    public val window: Long? = null,
)

/** The terminal lane's record, in splice's state folder. */
public class ClaudeLaneRecords(file: Path, log: LogSink) :
    FileStateRecords<ClaudeLaneRecord>(file, ClaudeLaneRecord.serializer(), ClaudeLaneRecord(), "claude", log) {

    /** The lane `claude` is on: the one chosen, or with no choice made, its head while [headHere] says there is one
     *  and the door otherwise. */
    public fun lane(headHere: ClaudeHeadHere): String = get().lane ?: if (headHere()) HEAD_LANE else DOOR_LANE
}

/** The lane `claude` runs on through the door. */
public const val DOOR_LANE: String = "door"

/** The lane `claude` runs on through its head, which carries the door's models (decision 9). */
public const val HEAD_LANE: String = "head"
