// NEW: Oct 12, 2026 — the record of a command a person removed from Models. Removing a command leaves every store it wrote
// in place (its requests, its sessions' transcripts, its usage), so this record is what keeps them findable once the head
// is gone from splice.toml: Requests resolves its key, Sessions reads its config directory, and the start sweep keeps its
// files. Re-adding the command drops the record, and the history joins it again.
package splice.storage.retired

import kotlinx.serialization.Serializable
import java.nio.file.Path

// why: the one file name, in the state dir the daemon and the CLI share.
private const val RETIRED_HEADS_FILE = "retired-heads.json"

/** One removed command: the head's key, the command a person typed, and the config directory its sessions wrote under. */
@Serializable
public data class RetiredHead(val key: String, val command: String, val configDir: String? = null)

/** The retired heads, one JSON file in the state dir. Every call reads the file, so a daemon and the CLI agree. */
public class RetiredHeads(stateDir: Path) {
    private val records = RetirementRecords(
        stateDir.resolve(RETIRED_HEADS_FILE),
        RetiredHead.serializer(),
        RetiredHead::key,
        "retired_heads.read",
    )

    /** A record that cannot be read leaves nothing retired: the commands stay gone from splice.toml either way. */
    public fun all(): List<RetiredHead> = records.all()

    /** Records [head], replacing an earlier record of the same key. */
    public fun retire(head: RetiredHead) {
        records.put(head)
    }

    /** Forgets [key]: the command is back, and its history is its own again. */
    public fun rejoin(key: String) {
        records.remove(key)
    }
}
