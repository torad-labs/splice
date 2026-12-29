package splice.codemode.bridge.history.durable

import splice.core.perf.InputDigest
import splice.storage.io.JSONL_LOCK_SUFFIX
import java.nio.file.Path

/** Stable history filenames share one identity digest across live and legacy authority. */
internal class CodeModeHistoryPaths(root: Path) {
    val directory: Path = root.resolve("history")

    /** The digest a conversation's files are named by. */
    fun digest(key: String): String = InputDigest.hex(key)

    fun journal(key: String): Path = directory.resolve(digest(key) + ".jsonl")

    fun legacy(key: String): Path = directory.resolve(digest(key) + ".json")

    /** The staging name a checkpoint of [live] is forced to before it replaces it. */
    fun checkpoint(live: Path): Path = live.resolveSibling("${live.fileName}.checkpoint")

    /** The staging name a migration to [live] is forced to before it becomes the journal. */
    fun migrating(live: Path): Path = live.resolveSibling("${live.fileName}.migrating")

    /** The sibling lock file JsonlSink.appendLine takes beside [file]. */
    fun lock(file: Path): Path = file.resolveSibling("${file.fileName}$JSONL_LOCK_SUFFIX")
}
