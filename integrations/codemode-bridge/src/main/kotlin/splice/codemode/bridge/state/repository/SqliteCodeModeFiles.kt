// NEW: W3-SQLite trial — owner-only layout for the per-head database, sidecars, temp area and backups.
// CREDENTIAL-WRITE-EXEMPT[2026-12-19]: code-mode durable state, never credentials. One head's DB files
// are created owner-only in its 0700 directory and the online backup exports use the same 0600 boundary.
package splice.codemode.bridge.state.repository

import splice.codemode.bridge.CodeModeStorageException
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal class SqliteCodeModeFiles {
    fun prepareDatabase(dbFile: Path) {
        if (Files.exists(dbFile, NOFOLLOW_LINKS)) return
        try {
            SecureFile.createNew0600(dbFile, ByteArray(0))
        } catch (failure: FileAlreadyExistsException) {
            // A concurrent opener created it first; both processes then tighten the same owner-only file.
            if (!Files.isRegularFile(dbFile, NOFOLLOW_LINKS)) throw failure
        }
    }

    fun ensureOwnerOnlyDirectory(dir: Path) {
        val open = SecureFile.ownerOnlyDirectory(dir)
        if (open != null) throw CodeModeStorageException.Access()
    }

    fun tightenStorage(dir: Path, dbFile: Path, tempDir: Path) {
        ensureOwnerOnlyDirectory(dir)
        ensureOwnerOnlyDirectory(tempDir)
        listOf(
            dbFile,
            dbFile.resolveSibling("${dbFile.fileName}-wal"),
            dbFile.resolveSibling("${dbFile.fileName}-shm"),
            dbFile.resolveSibling("${dbFile.fileName}-journal"),
        ).forEach(::tightenFile)
    }

    fun tightenFile(file: Path) {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return
        val failed = SecureFile.set0600(file)
        if (failed != null) throw CodeModeStorageException.Access()
    }

    fun prepareBackupTarget(target: Path) {
        ensureExportTarget(target)
        SecureFile.writeAtomic0600(target, ByteArray(0))
    }

    fun writeDowngrade(target: Path, text: String) {
        ensureExportTarget(target)
        SecureFile.writeAtomic0600(target, text)
        forceDirectory(target.toAbsolutePath().parent)
    }

    private fun ensureExportTarget(target: Path) {
        if (Files.isSymbolicLink(target)) throw CodeModeStorageException.Access()
        ensureOwnerOnlyDirectory(target.toAbsolutePath().parent)
    }

    fun forceDirectory(dir: Path) {
        if (!Files.isDirectory(dir)) return
        try {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        } catch (failure: IOException) {
            HandledFailures.record("codemode.sqlite.directory_force_failed", failure)
        }
    }
}
