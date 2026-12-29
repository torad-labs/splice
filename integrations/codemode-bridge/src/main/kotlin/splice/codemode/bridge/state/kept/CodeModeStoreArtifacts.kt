// NEW: W3-Cleanup — artifact classification, lock probing, and census helpers for Code Mode stores.
// Understands current journal/lock/hold/history layouts as well as SQLite WAL sidecars (-wal, -shm,
// -journal) and backup/downgrade artifacts so closed-store cleanup never splits a DB from its sidecars
// or unlinks files held by another process.
package splice.codemode.bridge.state.kept

import splice.codemode.bridge.state.handover.CodeModeHoldFiles
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.io.JSONL_LOCK_SUFFIX
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Lock inspection result for a Code Mode store directory on disk. */
internal data class CodeModeActiveLocks(
    val storeLocked: Boolean,
    val heldDigests: Set<String>,
)

/** Classifies Code Mode store files into atomic deletion units and probes cross-process lock files. */
internal class CodeModeStoreArtifacts {

    fun census(dir: Path, legacyFile: Path): CodeModeKeptCensus {
        val regular = buildList {
            addAll(regularFiles(dir))
            if (isCountableFile(legacyFile)) add(legacyFile)
        }
        var files = 0L
        var bytes = 0L
        var oldestMs: Long? = null
        for (file in regular) {
            try {
                val size = Files.size(file)
                val modified = Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis()
                files++
                bytes += size
                oldestMs = if (oldestMs == null) modified else minOf(oldestMs, modified)
            } catch (failure: NoSuchFileException) {
                HandledFailures.record("codex.kept_artifacts.census_vanished", failure)
            }
        }
        return CodeModeKeptCensus(files, bytes, oldestMs)
    }

    /** Probes `.held` and `.lock` files under [dir] without touching live DB/SHM files directly. */
    fun probeLocks(dir: Path): CodeModeActiveLocks {
        var storeLocked = false
        val heldDigests = HashSet<String>()
        lockFiles(dir).forEach { file ->
            if (CodeModeHoldFiles.heldElsewhere(file)) {
                val digest = conversationDigest(file)
                if (digest != null) heldDigests += digest else storeLocked = true
            }
        }
        return CodeModeActiveLocks(storeLocked = storeLocked, heldDigests = heldDigests)
    }

    /** The files another process may lock while it uses the store at [dir] or one conversation in it. */
    fun lockFiles(dir: Path): List<Path> = walkRegular(dir).filter { file ->
        val name = file.fileName.toString()
        name.endsWith(CodeModeHoldFiles.HELD_SUFFIX) || name.endsWith(JSONL_LOCK_SUFFIX)
    }

    /** Groups regular files into atomic units: SQLite DB + sidecars stay together, and journal + lock stay together. */
    fun groupUnits(files: List<Path>): List<List<Path>> {
        val grouped = LinkedHashMap<Path, MutableList<Path>>()
        for (file in files) {
            val key = unitKey(file)
            grouped.getOrPut(key) { mutableListOf() }.add(file)
        }
        return grouped.values.toList()
    }

    /** Returns the 64-char hex conversation digest when [file] is named for one, else null. */
    fun conversationDigest(file: Path): String? {
        val name = file.fileName.toString()
        val prefix = name.substringBefore('.')
        val isHex = prefix.length == DIGEST_HEX_LENGTH && prefix.all { it in '0'..'9' || it in 'a'..'f' }
        return prefix.takeIf { isHex && name.length > DIGEST_HEX_LENGTH }
    }

    /** Walks all regular non-hidden files under [dir], never following symlinks; throws if [dir] is unreadable. */
    fun regularFiles(dir: Path): List<Path> =
        walkRegular(dir).filter { !it.fileName.toString().startsWith(".") }

    /** Walks all regular files under [dir], never following symlinks; throws if [dir] is unreadable. */
    fun walkRegular(dir: Path): List<Path> {
        if (Files.notExists(dir, NOFOLLOW_LINKS) || Files.isSymbolicLink(dir)) return emptyList()
        return try {
            Files.walk(dir).use { walk ->
                walk.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
            }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("codex.kept_artifacts.walk_vanished", failure)
            emptyList()
        } catch (failure: IOException) {
            throw IOException("cannot read $dir: ${SafeFailureText.render(failure)}", failure)
        } catch (failure: UncheckedIOException) {
            // The walk is lazy: a folder below [dir] that cannot be read fails while it is consumed.
            val cause = checkNotNull(failure.cause)
            throw IOException("cannot read $dir: ${SafeFailureText.render(cause)}", failure)
        }
    }

    /** Deletes the single-file state [legacyFile] when it was last written before [beforeMs]. One that vanishes
     *  meanwhile is recorded as [vanishedTag]. */
    fun trimLegacy(legacyFile: Path, beforeMs: Long, vanishedTag: String) {
        if (!Files.isRegularFile(legacyFile, NOFOLLOW_LINKS)) return
        val modified = try {
            Files.getLastModifiedTime(legacyFile, NOFOLLOW_LINKS).toMillis()
        } catch (failure: NoSuchFileException) {
            HandledFailures.record(vanishedTag, failure)
            return
        }
        if (modified < beforeMs) Files.deleteIfExists(legacyFile)
    }

    /** Returns the canonical grouping key for [file] so DB sidecars and journal locks are never split. */
    private fun unitKey(file: Path): Path {
        sqliteBase(file)?.let { return it }
        val name = file.fileName.toString()
        return if (name.endsWith(JSONL_LOCK_SUFFIX)) {
            file.resolveSibling(name.removeSuffix(JSONL_LOCK_SUFFIX))
        } else {
            file
        }
    }

    /** Maps a SQLite DB file or its `-wal`/`-shm`/`-journal` sidecar to the main DB path, or null otherwise. */
    private fun sqliteBase(file: Path): Path? {
        val name = file.fileName.toString()
        val stripped = SQLITE_SIDECAR_SUFFIXES.firstOrNull { name.endsWith(it) }
            ?.let { name.removeSuffix(it) }
            ?: name
        val isDb = SQLITE_DB_SUFFIXES.any { stripped.endsWith(it) }
        return if (isDb) file.resolveSibling(stripped) else null
    }

    private fun isCountableFile(file: Path): Boolean =
        Files.isRegularFile(file, NOFOLLOW_LINKS) && !file.fileName.toString().startsWith(".")
}

// why: conversation journals and history files are named by their 64-character lowercase SHA-256 hex digest.
private const val DIGEST_HEX_LENGTH = 64

// why: SQLite WAL and rollback-journal sidecars must never be unlinked independently from their primary database file.
private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

// why: primary SQLite database file extensions recognized as atomic storage units with their sidecars.
private val SQLITE_DB_SUFFIXES = listOf(".db", ".sqlite", ".sqlite3")
