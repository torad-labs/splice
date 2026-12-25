package splice.lifecycle.seatd

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarConstants.DEFAULT_RCDSIZE
import org.apache.commons.compress.archivers.tar.TarConstants.LF_DIR
import org.apache.commons.compress.archivers.tar.TarConstants.LF_NORMAL
import org.apache.commons.compress.archivers.tar.TarConstants.LF_OFFSET
import org.apache.commons.compress.archivers.tar.TarConstants.LF_OLDNORM
import org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK
import org.apache.commons.compress.archivers.tar.TarConstants.NAMELEN
import splice.core.util.HandledFailures
import splice.lifecycle.upgrade.TRANSFER_BUFFER_BYTES
import java.io.EOFException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

private const val SYMLINK_OFFSET = LF_OFFSET + 1

private val COMMON_REGULAR_FILES = setOf(SEATD_BINARY, "LICENSE", "THIRD_PARTY_NOTICES.md")
private val LINUX_REGULAR_FILES = setOf(
    "libseatd_screen.so",
    "seatd.service",
    "seatd-holder.service",
    "seatd-web.service",
    "seatd-agy-mirror.service",
    "seatd-workflows.service",
)
private val DARWIN_REGULAR_FILES = setOf(
    "libseatd_screen.dylib",
    "ai.torad.seatd.plist",
    "ai.torad.seatd-holder.plist",
    "ai.torad.seatd-web.plist",
    "ai.torad.seatd-workflows.plist",
)
private val ALLOWED_SYMLINKS = setOf(
    SEAT_BINARY,
    SEATD_PIPE_BINARY,
    "seatd-daemon",
    "seatd-holder",
    "seatd-attach",
    "seatd-send",
    "seatd-web",
    "seatd-workflows",
)
private val REQUIRED_ENTRIES = COMMON_REGULAR_FILES + SEATD_PIPE_BINARY

/** Reads raw records so metadata entries are rejected, not interpreted or hidden by a higher-level tar iterator. */
internal class SeatdArchive {
    fun unpack(archive: Path, staging: Path, version: String, platform: SeatdPlatform): Boolean = try {
        Files.newInputStream(archive).use { raw ->
            GZIPInputStream(raw).use { input -> unpack(input, staging, version, platform) }
        }
    } catch (failure: ZipException) {
        HandledFailures.record("seatd_archive.unpack_zip", failure)
        false
    } catch (failure: EOFException) {
        HandledFailures.record("seatd_archive.unpack_eof", failure)
        false
    }

    private fun unpack(input: InputStream, staging: Path, version: String, platform: SeatdPlatform): Boolean {
        val key = platform.key() ?: return false
        val allowedRegular = COMMON_REGULAR_FILES + if (platform.linux) LINUX_REGULAR_FILES else DARWIN_REGULAR_FILES
        val state = UnpackState("seatd-$version-$key/", allowedRegular, staging)
        var header = input.readNBytes(DEFAULT_RCDSIZE)
        while (!zeroRecord(header)) {
            if (!extractEntry(header, input, state)) return false
            header = input.readNBytes(DEFAULT_RCDSIZE)
        }
        return state.complete() && zeroRecord(input.readNBytes(DEFAULT_RCDSIZE)) && onlyZerosRemain(input)
    }

    private fun extractEntry(header: ByteArray, input: InputStream, state: UnpackState): Boolean {
        val entry = parseHeader(header) ?: return false
        val type = header[LF_OFFSET]
        return when {
            type == LF_DIR -> acceptRootDir(entry, state)
            normalType(type) -> extractRegular(entry, input, state)
            type == LF_SYMLINK -> extractSymlink(header, entry, state)
            else -> false
        }
    }

    private fun parseHeader(header: ByteArray): TarArchiveEntry? {
        if (header.size != DEFAULT_RCDSIZE) return null
        val rawName = header.decodeToString(endIndex = NAMELEN).substringBefore('\u0000')
        return try {
            TarArchiveEntry(header).takeIf { it.isCheckSumOK && it.size >= 0 && it.name == rawName }
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("seatd_archive.parse_header", failure)
            null
        }
    }

    private fun acceptRootDir(entry: TarArchiveEntry, state: UnpackState): Boolean {
        val ok = entry.size == 0L && entry.name == state.prefix && !state.seenRootDir
        if (ok) state.seenRootDir = true
        return ok
    }

    private fun extractRegular(entry: TarArchiveEntry, input: InputStream, state: UnpackState): Boolean {
        val target = state.takeRegular(entry.name) ?: return false
        return copy(input, target, entry.size)
    }

    private fun extractSymlink(header: ByteArray, entry: TarArchiveEntry, state: UnpackState): Boolean {
        val rawLink = header.decodeToString(SYMLINK_OFFSET, SYMLINK_OFFSET + NAMELEN).substringBefore('\u0000')
        val validTarget = entry.size == 0L && rawLink == SEATD_BINARY && entry.linkName == SEATD_BINARY
        val target = if (validTarget) state.takeSymlink(entry.name) else null
        if (target == null) return false
        Files.createSymbolicLink(target, Path.of(SEATD_BINARY))
        return true
    }

    private fun normalType(flag: Byte): Boolean = flag == LF_NORMAL || flag == LF_OLDNORM

    private fun copy(input: InputStream, target: Path, size: Long): Boolean {
        val buffer = ByteArray(TRANSFER_BUFFER_BYTES)
        Files.newOutputStream(target, CREATE_NEW).use { file ->
            var remaining = size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) return false
                file.write(buffer, 0, count)
                remaining -= count.toLong()
            }
        }
        val padding = ((DEFAULT_RCDSIZE - size % DEFAULT_RCDSIZE) % DEFAULT_RCDSIZE).toInt()
        val bytes = input.readNBytes(padding)
        return bytes.size == padding && bytes.all { it.toInt() == 0 }
    }

    private fun zeroRecord(header: ByteArray): Boolean =
        header.size == DEFAULT_RCDSIZE && header.all { it.toInt() == 0 }

    private fun onlyZerosRemain(input: InputStream): Boolean {
        val bytes = ByteArray(TRANSFER_BUFFER_BYTES)
        var count = input.read(bytes)
        while (count >= 0) {
            if ((0 until count).any { bytes[it].toInt() != 0 }) return false
            count = input.read(bytes)
        }
        return true
    }

    private class UnpackState(
        val prefix: String,
        allowedRegular: Set<String>,
        staging: Path,
    ) {
        var seenRootDir: Boolean = false
        private val regularTargets: MutableMap<String, Path> = allowedRegular.associateTo(LinkedHashMap()) { name ->
            "$prefix$name" to staging.resolve(name)
        }
        private val symlinkTargets: MutableMap<String, Path> = ALLOWED_SYMLINKS.associateTo(LinkedHashMap()) { name ->
            "$prefix$name" to staging.resolve(name)
        }
        private val remainingRequired: MutableSet<String> = REQUIRED_ENTRIES.mapTo(LinkedHashSet()) { "$prefix$it" }

        fun takeRegular(entryName: String): Path? = regularTargets.remove(entryName)?.also {
            remainingRequired.remove(entryName)
        }

        fun takeSymlink(entryName: String): Path? = symlinkTargets.remove(entryName)?.also {
            remainingRequired.remove(entryName)
        }

        fun complete(): Boolean = remainingRequired.isEmpty()
    }
}
