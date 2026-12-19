// NEW: the SINGLE secure-credential-write primitive (#924 Phase 3). Five modules each had their own
// "write a 0600 token file": four were atomic (temp → ATOMIC_MOVE), but the newest — KimiOAuth's
// writeSecure — was the vulnerable write-then-chmod that leaves the token WORLD-READABLE for a
// window and can tear under a concurrent reader. MgmtKey/Codex/Grok/LoginIo each re-derived the
// correct version AND wrote the same warning comment about the gap kimi still had. Extracting the
// correct primitive once and routing every credential write through it makes the regression class
// inexpressible: a token path can only be written the atomic-0600 way. core is framework-free
// (JDK-only here), so every provider + app can depend on this.
package splice.storage.io

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/** V4-278: what [SecureFile.ownerOnlyFile] did to one existing file. */
public sealed class FileTightening {
    /** Nothing in it was open to other accounts. */
    public data object Held : FileTightening()

    /** It was [was] and is [now], owner-only. */
    public data class Tightened(val was: String, val now: String) : FileTightening()

    /** Still open, or not known to be closed: [why]. */
    public data class Open(val why: String) : FileTightening()
}

// v0.4.0 review round 2: every result here is a verdict the caller must act on (ownerOnlyDirectory's
// "why it is still open"); with RETURN_VALUE_NOT_USED an error, dropping one does not compile.
@MustUseReturnValues
public object SecureFile {
    internal const val OWNER_ONLY_MODE: String = "rw-------"
    private val OWNER_ONLY = PosixFilePermissions.fromString(OWNER_ONLY_MODE)
    private val OWNER_ONLY_DIR = PosixFilePermissions.fromString("rwx------")
    private val OPEN_TO_OTHERS = PosixFilePermissions.fromString("---rwxrwx")

    /** The attribute that makes a file 0600 at its creation, for a channel opened with CREATE (a lock file); null
     *  where the default filesystem keeps no POSIX modes, since it would refuse the attribute. */
    public val CREATE_0600: FileAttribute<*>? =
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            PosixFilePermissions.asFileAttribute(OWNER_ONLY)
        } else {
            null
        }

    /** Sets [file] to exactly 0600, for a file made by a call that takes no attribute (a bound socket); why it could
     *  not, or null. Unlike [ownerOnlyFile], the owner's execute bit goes too. */
    public fun set0600(file: Path): String? = try {
        Cancellables.runCatchingCancellable { Files.setPosixFilePermissions(file, OWNER_ONLY) }
            .exceptionOrNull()?.let { SafeFailureText.render(it) }
    } catch (failure: UnsupportedOperationException) {
        // Passed through by runCatchingCancellable, so caught here by name (see ownerOnlyDirectory).
        HandledFailures.record("secure_file.set0600_unsupported_posix", failure)
        "its filesystem keeps no POSIX modes"
    }

    /**
     * V4-174: the DIRECTORY form of the same law, for a store whose every file carries private
     * content (a head's request/response trace). Owner-only (0700) from the instant the directory
     * exists, and re-asserted on every call, so a directory an operator recreated by hand, or that
     * a sweep emptied and a later write recreated, is never left at the umask's default. The files
     * inside need no mode of their own: a directory nobody else can traverse is the boundary.
     *
     * Returns null when the directory is owner-only afterwards, or when its filesystem keeps no
     * POSIX modes at all (nothing to hold); otherwise WHY it is still open, for the caller to say.
     * The answer is read off the mode the directory ends up with (v0.4.0 review): every chmod
     * failure used to be discarded as "unsupported", which a Linux filesystem never is, so a
     * refused chmod (a directory another account owns) left it open with nothing said, and a mount
     * that accepts a chmod and keeps its own bits says nothing even when the call succeeds.
     */
    public fun ownerOnlyDirectory(dir: Path): String? {
        try {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR))
        } catch (failure: UnsupportedOperationException) {
            HandledFailures.record("secure_file.create_directories_unsupported_posix", failure)
            Files.createDirectories(dir)
        }
        val held = try {
            Cancellables.runCatchingCancellable {
                Files.setPosixFilePermissions(dir, OWNER_ONLY_DIR)
                Files.getPosixFilePermissions(dir)
            }
        } catch (failure: UnsupportedOperationException) {
            // No POSIX modes on this filesystem: nothing to hold. Caught here, by name —
            // runCatchingCancellable passes it through, so a branch for it in getOrElse never ran
            // and the "null" this KDoc promises was a throw (v0.4.0 review round 2).
            HandledFailures.record("secure_file.owner_only_directory_unsupported_posix", failure)
            return null
        }
        return held.fold(
            onSuccess = { mode ->
                val open = mode.any { it in OPEN_TO_OTHERS }
                if (open) "its mode stayed ${PosixFilePermissions.toString(mode)}" else null
            },
            onFailure = { failure -> SafeFailureText.render(failure) },
        )
    }

    /**
     * V4-278: the FILE form of [ownerOnlyDirectory], for a file that already exists and was written
     * before splice wrote it owner-only (splice.toml and its backups, which can hold header secrets).
     * Every group and other bit is dropped and the owner's are kept, so 0644 becomes 0600 and an
     * operator's 0400 stays 0400. A link is followed to its target. The answer is read off the mode
     * the file ends with: another account's file, a read-only filesystem and a filesystem with no
     * POSIX modes all answer [FileTightening.Open] with why, never a throw.
     */
    public fun ownerOnlyFile(file: Path): FileTightening {
        val read = try {
            Cancellables.runCatchingCancellable { Files.getPosixFilePermissions(file) }
        } catch (failure: UnsupportedOperationException) {
            // Passed through by runCatchingCancellable, so caught here by name (see ownerOnlyDirectory).
            HandledFailures.record("secure_file.owner_only_file_unsupported_posix", failure)
            return FileTightening.Open("its filesystem keeps no POSIX modes")
        }
        return read.fold(
            onSuccess = { before ->
                if (before.none { it in OPEN_TO_OTHERS }) FileTightening.Held else tighten(file, before)
            },
            onFailure = { failure -> FileTightening.Open(SafeFailureText.render(failure)) },
        )
    }

    private fun tighten(file: Path, before: Set<PosixFilePermission>): FileTightening =
        Cancellables.runCatchingCancellable {
            Files.setPosixFilePermissions(file, before - OPEN_TO_OTHERS)
            Files.getPosixFilePermissions(file)
        }.fold(
            onSuccess = { after ->
                val now = PosixFilePermissions.toString(after)
                if (after.any { it in OPEN_TO_OTHERS }) {
                    FileTightening.Open("its mode stayed $now")
                } else {
                    FileTightening.Tightened(PosixFilePermissions.toString(before), now)
                }
            },
            onFailure = { failure -> FileTightening.Open(SafeFailureText.render(failure)) },
        )

    /**
     * Write [content] to [path] with owner-only (0600) perms from the instant the file exists — no
     * world-readable window — and swap it in atomically, so a concurrent reader never observes a
     * torn or half-written credential. Parent dirs are created. On a non-POSIX filesystem the 0600
     * attribute is best-effort (the atomic move still holds).
     */
    public fun writeAtomic0600(path: Path, content: String) {
        writeAtomic(path, content, OWNER_ONLY)
    }

    /** The same owner-only atomic replacement for binary content. */
    public fun writeAtomic0600(path: Path, content: ByteArray) {
        writeAtomic(path, content, OWNER_ONLY)
    }

    /**
     * [writeAtomic0600] for a file that is someone else's and keeps a mode of its own (Claude Code's settings file):
     * [content] is staged owner-only beside [path] and takes [mode] before it is swapped in, so the file is never
     * seen under its name at any other mode.
     */
    public fun writeAtomic(path: Path, content: String, mode: Set<PosixFilePermission>) {
        writeAtomic(path, content.toByteArray(Charsets.UTF_8), mode)
    }

    private fun writeAtomic(path: Path, content: ByteArray, mode: Set<PosixFilePermission>) {
        // V4-284: absolute first, so a bare name (SPLICE_CONFIG=splice.toml) has the working directory
        // as its parent instead of null.
        val parent = path.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = ownerOnlyTemp(parent)
        Cancellables.runCatchingCancellable {
            // The bytes reach the disk before the name moves, so a power cut leaves the old file or the new one, never an
            // empty one (Oct 13: a cut during splice add could leave an empty splice.toml).
            FileChannel.open(tmp, StandardOpenOption.WRITE).use { channel ->
                writeAll(channel, content)
                channel.force(true)
            }
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(tmp, mode) },
                "secure_file.stage_posix_perms",
            )
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { Files.deleteIfExists(tmp) },
                "secure_file.delete_temp_after_write_failure",
            )
            throw it
        }
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(path, mode) },
            "secure_file.target_posix_perms",
        )
    }

    /**
     * V4-275: create [path] holding [bytes], owner-only (0600) from the instant it exists, and only
     * when nothing is there: a file (or a dangling link) that appeared since the caller looked is never
     * written through or over; that throws FileAlreadyExistsException. On a non-POSIX filesystem the
     * mode is best-effort, as in [writeAtomic0600].
     *
     * The name appears whole or not at all (Oct 12 spec pass, §1 "failed setup leaves
     * the previous config usable"): the bytes go to a 0600 sibling, reach the disk, and are then hard-
     * linked to [path], which is atomic and refuses an existing name. Written in place, a first run
     * killed mid-write left a partial splice.toml that boot refused and never wrote again. A filesystem
     * that keeps no hard links falls back to that in-place write.
     */
    public fun createNew0600(path: Path, bytes: ByteArray) {
        val parent = path.toAbsolutePath().parent
        val temp = ownerOnlyTemp(parent)
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                writeAll(channel, bytes)
                channel.force(true)
            }
            linkOrWrite(path, temp, bytes)
        } finally {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { Files.deleteIfExists(temp) },
                "secure_file.delete_staging_temp",
            )
        }
    }

    private fun linkOrWrite(path: Path, temp: Path, bytes: ByteArray) {
        try {
            Files.createLink(path, temp)
        } catch (failure: UnsupportedOperationException) {
            HandledFailures.record("secure_file.create_link_unsupported", failure)
            createInPlace(path, bytes)
        } catch (failure: FileSystemException) {
            // The name is taken, or the filesystem refuses link(2) (EPERM on vfat and some mounts). The in-place write
            // answers both: CREATE_NEW refuses a taken name with FileAlreadyExistsException before writing a byte.
            HandledFailures.record("secure_file.create_link_fallback", failure)
            createInPlace(path, bytes)
        }
    }

    private fun createInPlace(path: Path, bytes: ByteArray) {
        val options = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val channel = try {
            Files.newByteChannel(path, options, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        } catch (failure: UnsupportedOperationException) {
            HandledFailures.record("secure_file.create_in_place_unsupported_posix", failure)
            Files.newByteChannel(path, options)
        }
        Channels.newOutputStream(channel).use { it.write(bytes) }
    }

    /** Every byte of [bytes] into [channel]: one write may take fewer than it was given, and the staged file must be
     *  whole before it replaces the target. */
    private fun writeAll(channel: FileChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            val _ = channel.write(buffer)
        }
    }

    /** An empty owner-only file beside the eventual one in [parent], so a later move or link stays on its volume. */
    private fun ownerOnlyTemp(parent: Path): Path =
        try {
            Files.createTempFile(parent, ".secure", ".tmp", PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        } catch (failure: UnsupportedOperationException) {
            // IO-004: no POSIX attribute support at creation — the file briefly exists at default
            // (often world-readable) perms. Close the window before any content is written: set
            // owner-only perms first, best-effort (a non-POSIX filesystem has no perms to set, and
            // the atomic move afterward still holds), THEN write the content.
            HandledFailures.record("secure_file.owner_only_temp_unsupported_posix", failure)
            val fallback = Files.createTempFile(parent, ".secure", ".tmp")
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { Files.setPosixFilePermissions(fallback, OWNER_ONLY) },
                "secure_file.temp_posix_perms",
            )
            fallback
        }
}

/** V4-284: how a directory's entries are read. A port, so a test can fail a listing partway: Files.list
 *  reads lazily and throws UncheckedIOException when an entry cannot be read mid-iteration. */
public fun interface DirectoryListing {
    public fun list(dir: Path): List<Path>
}

/** The listing every caller uses in production: the directory's entries, read whole and closed. */
public object FilesListing : DirectoryListing {
    override fun list(dir: Path): List<Path> = Files.list(dir).use { it.toList() }
}
