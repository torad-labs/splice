// NEW: W3-Cleanup — closed-store census, safe age-trim, clear, and complete closed-store removal.
// Handles heads that do not currently have an open bridge in this process (removed heads, disabled
// code mode, or offline heads), respecting cross-process handover/store locks and keeping SQLite
// database files grouped atomically with their -wal/-shm/-journal sidecars and backup/downgrade files.
package splice.codemode.bridge.state.kept

import splice.codemode.bridge.state.letgo.CODE_MODE_LET_GO_FILE
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Maintenance and removal operations for a Code Mode store that is not open in this process. */
public class CodeModeClosedStore(
    private val dir: Path,
    private val legacyFile: Path,
) : CodeModeKeptStore {
    private val artifacts = CodeModeStoreArtifacts()

    override fun census(): CodeModeKeptCensus = artifacts.census(dir, legacyFile)

    override fun trimBefore(beforeMs: Long) {
        trimDirectory(beforeMs)
        trimLegacy(beforeMs)
    }

    override fun clear() {
        trimBefore(Long.MAX_VALUE)
    }

    /**
     * Removes a closed Code Mode store whole — including current journals/locks/history/let-go,
     * legacy single-file state, and future SQLite DB files, `-wal`/`-shm`/`-journal` sidecars,
     * and backup/downgrade artifacts. Refuses without unlinking if [openInProcess] is true or an
     * active cross-process hold/store lock is detected.
     */
    public fun removeClosedStore(openInProcess: Boolean = false): CodeModeStoreRemoval = when {
        openInProcess -> CodeModeStoreRemoval.Refused("code-mode store is open")
        Files.isSymbolicLink(dir) -> CodeModeStoreRemoval.Refused("code-mode path is a symbolic link")
        else -> removeAfterLockProbe()
    }

    private fun removeAfterLockProbe(): CodeModeStoreRemoval {
        val locks = try {
            artifacts.probeLocks(dir)
        } catch (failure: IOException) {
            return CodeModeStoreRemoval.Failed(
                failures = listOf(CodeModeArtifactFailure(dir, failure)),
                legacyRemoved = false,
            )
        }
        return if (locks.anyActive) {
            CodeModeStoreRemoval.Refused("code-mode store is held by another process")
        } else {
            deleteClosedArtifacts()
        }
    }

    private fun trimDirectory(beforeMs: Long) {
        if (!Files.exists(dir, NOFOLLOW_LINKS) || Files.isSymbolicLink(dir)) return
        val locks = artifacts.probeLocks(dir)
        if (locks.storeLocked) return
        val removedConversation = trimUnits(beforeMs, locks.heldDigests)
        if (removedConversation) {
            Files.deleteIfExists(dir.resolve(CODE_MODE_LET_GO_FILE))
        }
        pruneEmptySubdirs()
    }

    private fun trimUnits(beforeMs: Long, heldDigests: Set<String>): Boolean {
        var removedConversation = false
        for (unit in artifacts.groupUnits(artifacts.regularFiles(dir))) {
            val eligible = !isSpared(unit, heldDigests) && unitLastModified(unit) < beforeMs
            if (eligible && deleteUnit(unit)) {
                if (unit.any { artifacts.conversationDigest(it) != null }) {
                    removedConversation = true
                }
            }
        }
        return removedConversation
    }

    private fun trimLegacy(beforeMs: Long) {
        if (!Files.isRegularFile(legacyFile, NOFOLLOW_LINKS)) return
        val modified = try {
            Files.getLastModifiedTime(legacyFile, NOFOLLOW_LINKS).toMillis()
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("codex.closed_store.legacy_vanished", failure)
            return
        }
        if (modified < beforeMs) {
            Files.deleteIfExists(legacyFile)
        }
    }

    private fun isSpared(unit: List<Path>, heldDigests: Set<String>): Boolean =
        unit.any { file ->
            val digest = artifacts.conversationDigest(file)
            digest != null && digest in heldDigests
        }

    private fun unitLastModified(unit: List<Path>): Long {
        var newest = Long.MIN_VALUE
        for (file in unit) {
            try {
                newest = maxOf(newest, Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis())
            } catch (failure: NoSuchFileException) {
                HandledFailures.record("codex.closed_store.unit_vanished", failure)
            }
        }
        return newest
    }

    private fun deleteUnit(unit: List<Path>): Boolean {
        var anyDeleted = false
        for (file in unit) {
            if (Files.deleteIfExists(file)) anyDeleted = true
        }
        return anyDeleted
    }

    private fun deleteClosedArtifacts(): CodeModeStoreRemoval {
        val failures = mutableListOf<CodeModeArtifactFailure>()
        var legacyRemoved = false
        try {
            legacyRemoved = Files.deleteIfExists(legacyFile)
        } catch (failure: IOException) {
            failures += CodeModeArtifactFailure(legacyFile, failure)
        }
        val storeRemoved = deleteStoreTree(failures)
        return if (failures.isNotEmpty()) {
            CodeModeStoreRemoval.Failed(failures, legacyRemoved)
        } else {
            CodeModeStoreRemoval.Removed(legacyRemoved, storeRemoved)
        }
    }

    private fun deleteStoreTree(failures: MutableList<CodeModeArtifactFailure>): Boolean {
        if (!Files.exists(dir, NOFOLLOW_LINKS)) return false
        val paths = try {
            Files.walk(dir).use { walk -> walk.toList() }.sortedDescending()
        } catch (failure: IOException) {
            failures += CodeModeArtifactFailure(dir, failure)
            return false
        }
        val before = failures.size
        for (path in paths) {
            try {
                Files.deleteIfExists(path)
            } catch (failure: IOException) {
                failures += CodeModeArtifactFailure(path, failure)
            }
        }
        return failures.size == before && paths.isNotEmpty()
    }

    private fun pruneEmptySubdirs() {
        val dirs = try {
            Files.walk(dir).use { walk ->
                walk.filter { it != dir && Files.isDirectory(it, NOFOLLOW_LINKS) }.toList()
            }.sortedDescending()
        } catch (failure: IOException) {
            throw IOException("cannot list $dir: ${SafeFailureText.render(failure)}", failure)
        }
        for (sub in dirs) {
            val empty = Files.list(sub).use { !it.findFirst().isPresent }
            if (empty) Files.deleteIfExists(sub)
        }
    }
}
