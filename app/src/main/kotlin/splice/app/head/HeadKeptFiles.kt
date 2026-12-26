// NEW: V4-260 — the files a head keeps are deleted at the daemon's start once their use is over, not
// only when the head next writes. A disk-writes audit (99244e63a) found three stores holding a
// head's private content past it: an expired compaction answer waited for that head's next save,
// code-mode state stayed after code mode was turned off or the head was removed, and trace days
// stayed after trace was turned off. What happens now (V4-286 says it as it is): an expired
// compaction answer goes at its head's start or at that head's next save, whichever comes first;
// code-mode state goes at the first start with code mode off or the head gone from splice.toml; trace
// days go at the first start with trace off or the head gone; a head's own state dir, `heads/<key>/`
// (V4-334), goes at the first start with the head gone. 0.8.0: none of it goes while a part of splice.toml is off.
//
// W3-Cleanup: Code Mode store removal routes through CodeModeClosedStore.removeClosedStore, which
// verifies the store is neither open in-process nor held by a retiring daemon's OS lock before
// removing current journals/locks/history and future SQLite DBs, sidecars, backups, and downgrade
// artifacts. Blind recursive walks of `heads/<key>/` never descend into a live or held Code Mode store.
//
// EVERY OUTCOME IS LOGGED AS IT IS (V4-286). A file that could not be deleted, or a directory that
// could not be listed, is a log line naming it and why, never a "deleted" line or silence, and never an
// exception out of the daemon's start. A trace value that is not a bool keeps the head's trace days:
// ConfigService has already named that value as refused, and a typo is not "trace is off".
package splice.app.head

import splice.app.control.kept.CodeModeLiveStores
import splice.app.control.kept.NoLiveCodeModeStores
import splice.codemode.bridge.state.kept.CodeModeClosedStore
import splice.codemode.bridge.state.kept.CodeModeStoreRemoval
import splice.core.config.BoolKnobWords
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.head.compact.FileCompactionRecordings
import splice.storage.DayFileStores
import splice.storage.DayFiles
import splice.storage.DayPurge
import splice.storage.DirectoryEntries
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class HeadKeptFiles(
    private val statePaths: StatePaths,
    private val log: LogSink,
    private val liveCodeMode: CodeModeLiveStores = NoLiveCodeModeStores(),
    /** True while a part of splice.toml is off: a name missing from the topology, or a switch that reads off, may only
     *  be the mistake, so nothing a head keeps is deleted. An expired answer still goes: its own clock says so. */
    private val keeps: Boolean = false,
) {

    /** At [key]'s start: its expired compaction answers go, its code-mode state goes unless [codeMode]
     *  (the provider's codeModeEnabled, which the Codex arm builds its bridge on), and its trace days
     *  go unless [trace], or unless [traceWritten], the head's trace value in splice.toml, is not a
     *  bool. */
    fun atStart(key: String, codeMode: Boolean, trace: Boolean, traceWritten: String?) {
        booksAtStart(key, codeMode)
        traceAtStart(key, trace, traceWritten)
    }

    /** Sweep only the shared accounting/code-mode files of [key], leaving trace stores to each route's own key. */
    fun booksAtStart(key: String, codeMode: Boolean) {
        FileCompactionRecordings(statePaths.compactionRecordingsDir(key), log).sweep()
        if (!codeMode && !keeps) dropCodeMode(key, "code mode is off")
    }

    fun traceAtStart(key: String, trace: Boolean, traceWritten: String?) {
        val unread = traceWritten != null && BoolKnobWords.of(traceWritten) == null
        when {
            trace || keeps -> Unit
            unread -> log("[$key] trace days kept: its trace value '$traceWritten' is not true or false\n")
            else -> dropTrace(key, "trace is off")
        }
    }

    /** A detached trace is not a second owner of quota or compaction state. */
    fun ofRemovedHeads(topology: Topology, retired: Collection<String>): Set<String> {
        val keys = splice.core.topology.gateway.BooksKeys(topology)
        return ofRemovedHeads(topology.heads.keys + retired + keys.all(), keys.traceKeys() + retired)
    }

    /** At the daemon's start: every kept file of a head that is not in [heads]. */
    fun ofRemovedHeads(heads: Set<String>, traceKeys: Set<String> = heads): Set<String> {
        if (keeps) {
            log("[kept-files] nothing of a removed head was deleted, because a part of splice.toml is off\n")
            return listed(statePaths.traceDir) { DayFileStores(it).owners(traceKeys) }.intersect(traceKeys)
        }
        listed(statePaths.compactionsDir) { DirectoryEntries.of(it) }
            .filter { it.fileName.toString() !in heads }
            .forEach { dir -> FileCompactionRecordings(dir, log).purge() }
        listed(statePaths.stateDir) { DirectoryEntries.of(it) }
            .map { it.fileName.toString() }
            .filter { it.endsWith(CODE_MODE_STATE_SUFFIX) }
            .map { it.removeSuffix(CODE_MODE_STATE_SUFFIX) }
            .filter { it !in heads }
            .forEach { key -> dropCodeMode(key, "the head is no longer in splice.toml") }
        val traces = listed(statePaths.traceDir) { DayFileStores(it).owners(traceKeys) }
        traces.filter { it !in traceKeys }.forEach { key ->
            dropTrace(key, "the head is no longer in splice.toml")
        }
        // V4-334: a head's own state dir (its Responses reasoning, per conversation) goes with the head.
        listed(statePaths.headsDir) { DirectoryEntries.of(it) }
            .filter { it.fileName.toString() !in heads }
            .forEach { dir -> dropHeadState(dir, "the head is no longer in splice.toml") }
        return traces.intersect(traceKeys)
    }

    /** Removes a removed head's state directory. Its Code Mode store is removed first through closed-store
     *  removal so a live or handover-held store is never blindly unlinked. */
    private fun dropHeadState(dir: Path, why: String) {
        val key = dir.fileName.toString()
        val codeModeDir = dir.resolve(CODE_MODE_DIR)
        val codeModeBlocked = Files.exists(codeModeDir, NOFOLLOW_LINKS) && !dropCodeMode(key, why)
        val entries = listed(dir) { DirectoryEntries.of(it) }
            .filterNot { codeModeBlocked && it == codeModeDir }
        val failed = deleteSubtrees(entries)
        failed.forEach { (path, failure) ->
            log("[$key] head state $path could not be deleted (${SafeFailureText.render(failure)}): $why\n")
        }
        if (codeModeBlocked || failed.isNotEmpty()) return
        val dirFailure = Cancellables.runCatchingCancellable { Files.deleteIfExists(dir) }.exceptionOrNull()
        if (dirFailure != null) {
            log("[$key] head state $dir could not be deleted (${SafeFailureText.render(dirFailure)}): $why\n")
        } else {
            log("[$key] head state deleted: $why\n")
        }
    }

    private fun deleteSubtrees(roots: Collection<Path>): List<Pair<Path, Throwable>> =
        roots.flatMap { root ->
            listed(root) { Files.walk(it).use { walk -> walk.toList() } }.sortedDescending()
        }.mapNotNull { path ->
            Cancellables.runCatchingCancellable { Files.deleteIfExists(path) }.exceptionOrNull()?.let { path to it }
        }

    /** Removes the head's closed Code Mode store and legacy single file. Returns true when nothing live/failed stays. */
    private fun dropCodeMode(key: String, why: String): Boolean {
        val store = CodeModeClosedStore(
            dir = statePaths.headsDir.resolve(key).resolve(CODE_MODE_DIR),
            legacyFile = statePaths.stateDir.resolve("$key$CODE_MODE_STATE_SUFFIX"),
        )
        return when (val outcome = store.removeClosedStore(openInProcess = key in liveCodeMode.open())) {
            is CodeModeStoreRemoval.Removed -> {
                if (outcome.legacyRemoved) log("[$key] code-mode state deleted: $why\n")
                if (outcome.storeRemoved) log("[$key] code-mode conversations deleted: $why\n")
                true
            }
            is CodeModeStoreRemoval.Refused -> {
                log("[$key] code-mode state kept (${outcome.reason}): $why\n")
                false
            }
            is CodeModeStoreRemoval.Failed -> {
                if (outcome.legacyRemoved) log("[$key] code-mode state deleted: $why\n")
                outcome.failures.forEach { failure ->
                    log(
                        "[$key] code-mode artifact ${failure.path} could not be deleted " +
                            "(${SafeFailureText.render(failure.cause)}): $why\n",
                    )
                }
                false
            }
        }
    }

    private fun dropTrace(key: String, why: String) {
        when (val purge = DayFiles(statePaths.traceDir, key).purge()) {
            is DayPurge.Unlisted ->
                log("[$key] trace days could not be listed (${SafeFailureText.render(purge.failure)}): $why\n")
            is DayPurge.Listed -> {
                if (purge.deleted.isNotEmpty()) log("[$key] ${purge.deleted.size} trace day file(s) deleted: $why\n")
                purge.failed.forEach { (file, failure) ->
                    log("[$key] trace file $file could not be deleted (${SafeFailureText.render(failure)}): $why\n")
                }
            }
        }
    }

    /** What [list] finds in [dir]: none when [dir] does not exist, and none with a log line naming
     *  [dir] and why when it cannot be listed, so a removed head's files there wait for the next start. */
    private inline fun <T> listed(dir: Path, list: (Path) -> Collection<T>): Collection<T> =
        Cancellables.runCatchingCancellable { list(dir) }.getOrElse { failure ->
            log(
                "[kept-files] $dir could not be listed (${SafeFailureText.render(failure)}): " +
                    "a removed head's files there stay until the next start\n",
            )
            emptyList()
        }
}
