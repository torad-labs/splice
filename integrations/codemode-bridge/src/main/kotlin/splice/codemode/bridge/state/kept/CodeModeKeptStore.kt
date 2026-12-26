// NEW: W3-Cleanup — repository-level maintenance contract for Code Mode durable state.
// Settings census, history window trimming, clear, and closed-store removal route through this
// contract instead of walking and unlinking live files directly, so file-based and future SQLite
// WAL repositories both own their durable lifecycle without external unlink races.
package splice.codemode.bridge.state.kept

import java.nio.file.Path

/** Durable Code Mode data held by a store: item/file count, total bytes, and oldest last-activity time. */
public data class CodeModeKeptCensus(
    val files: Long,
    val bytes: Long,
    val oldestMs: Long?,
)

/** Repository-level maintenance operations for a single head's Code Mode durable store. */
public interface CodeModeKeptStore {
    /** Counts what durable Code Mode work this store holds. Throws if the backing store cannot be read. */
    public fun census(): CodeModeKeptCensus

    /** Removes durable records and history last active before [beforeMs], sparing in-use conversations. */
    public fun trimBefore(beforeMs: Long)

    /** Clears all durable Code Mode work except conversations currently in use. */
    public fun clear()
}

/** One artifact that could not be removed during closed-store cleanup. */
public data class CodeModeArtifactFailure(
    val path: Path,
    val cause: Throwable,
)

/** Outcome of attempting to remove a closed Code Mode store and its legacy single-file copy. */
public sealed class CodeModeStoreRemoval {
    /** Closed store removal completed with no remaining deletion failures. */
    public data class Removed(
        val legacyRemoved: Boolean,
        val storeRemoved: Boolean,
    ) : CodeModeStoreRemoval()

    /** Removal was refused because the store is open in this process or locked by another process. */
    public data class Refused(val reason: String) : CodeModeStoreRemoval()

    /** Removal attempted to delete closed artifacts, but one or more paths could not be listed or deleted. */
    public data class Failed(
        val failures: List<CodeModeArtifactFailure>,
        val legacyRemoved: Boolean,
    ) : CodeModeStoreRemoval()
}
