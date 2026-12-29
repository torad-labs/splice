// NEW: Oct 10, 2026 — the stores a history cut reaches that are not turn records: parked compaction summaries,
// reasoning kept between turns, the native message phases kept beside it (Nov 9, 2026), code mode work and the
// record of sessions seen, cleared by the same save that cuts the records. Transcript copies are not among them:
// they keep their own days, transcriptCopyDays, and each new copy removes the ones past them.
//
// Every one is cut by its last activity, never by whether it could still be resumed: nearly
// everything is resumable while its file exists, so that exception would keep months of data after "Today only".
//
// Code mode work is trimmed through repository-level operations (CodeModeKept -> live CodeModeKeptStore /
// closed CodeModeClosedStore) rather than raw file aging, so open stores trim rows/conversations safely
// without external unlink races and closed stores keep DB sidecars and handover locks intact. The phase files
// are cut whether or not a head holds them: a phase is used only when the transcript matches it
// (ResponsesAssistantPhaseHistory), an absent one reads as no phase, and the next record starts a new file.
package splice.app.control.mount

import splice.app.control.kept.CodeModeKept
import splice.app.control.kept.CodeModeLiveStores
import splice.app.control.kept.NoLiveCodeModeStores
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.sessions.registry.SEEN_SESSIONS_DIR
import splice.sessions.registry.SEEN_SESSIONS_KEY
import splice.storage.config.ASSISTANT_PHASES_DIR
import splice.storage.config.REASONING_DIR
import splice.storage.config.StatePaths
import splice.storage.io.AgedFiles
import java.nio.file.Files
import java.nio.file.Path

private const val COMPACTION_SUMMARIES = "compaction_summaries"

internal class KeptHistoryStores(
    private val paths: StatePaths,
    /** Open Code Mode repositories by head key; trimmed via repository-level operations instead of AgedFiles. */
    private val liveCodeMode: CodeModeLiveStores = NoLiveCodeModeStores(),
) {

    /** Clears what the cut reaches, every store whatever an earlier one did, and names the first that could not be. */
    fun trimBefore(momentMs: Long): String? = listOfNotNull(
        summariesCleared(momentMs),
        filedCleared(momentMs),
        CodeModeKept(paths, liveCodeMode).trimBefore(momentMs),
    ).firstOrNull()

    private fun summariesCleared(momentMs: Long): String? {
        val listed = Cancellables.runCatchingCancellable { summaries() }
            .getOrElse { return "$COMPACTION_SUMMARIES: ${SafeFailureText.render(it)}" }
        return cleared(COMPACTION_SUMMARIES, listed, momentMs).firstOrNull()
    }

    private fun filedCleared(momentMs: Long): String? {
        val listed = Cancellables.runCatchingCancellable { filed() }
            .getOrElse { return "the kept stores: ${SafeFailureText.render(it)}" }
        return listed.flatMap { (key, dirs) -> cleared(key, dirs, momentMs) }.firstOrNull()
    }

    /** Clears each of [dirs] whatever an earlier one did, and names each that could not be. */
    private fun cleared(key: String, dirs: List<AgedFiles>, momentMs: Long): List<String> = dirs.mapNotNull { dir ->
        Cancellables.runCatchingCancellable { dir.deleteBefore(momentMs) }.exceptionOrNull()?.let {
            "$key: ${SafeFailureText.render(it)}"
        }
    }

    /** Each head's parked compaction summaries (`compactions/<head>`), including a head that has left splice.toml. */
    private fun summaries(): List<AgedFiles> {
        val root = paths.compactionsDir
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { entries ->
            entries.filter { Files.isDirectory(it) }.map { AgedFiles(it) }.toList()
        }
    }

    /** The stores of plain files, by the name the page owns the words for. */
    private fun filed(): Map<String, List<AgedFiles>> = mapOf(
        "reasoning" to headDirs(REASONING_DIR).map { AgedFiles(it) },
        "assistant_phases" to headDirs(ASSISTANT_PHASES_DIR).map { AgedFiles(it) },
        // the record of sessions seen, each file dated by its session's last activity (SeenSessions)
        SEEN_SESSIONS_KEY to listOf(AgedFiles(paths.stateDir.resolve(SEEN_SESSIONS_DIR))),
    )

    /** Every head's directory of one kind (`heads/<key>/<leaf>`), including a head that has left splice.toml: its
     *  files are still on the disk, which is what Your data counts. A kind no head ever wrote is none. */
    private fun headDirs(leaf: String): List<Path> {
        val heads = paths.headsDir
        if (!Files.isDirectory(heads)) return emptyList()
        return Files.list(heads).use { entries ->
            entries.map { it.resolve(leaf) }.filter { Files.isDirectory(it) }.toList()
        }
    }
}
