// Ownership marker and location helpers for SideBySideLaunchers.
package splice.app.desktop.setup.launcher

import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

internal object MacAppMarker {
    fun readLines(marker: Path): List<String>? = if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
        null
    } else {
        Cancellables.runCatchingBestEffort { Files.readAllLines(marker) }
            .onFailure { HandledFailures.record("desktop.launchers.read_marker", it) }
            .getOrNull()
            ?.takeIf { lines -> lines.firstOrNull { it.isNotBlank() }?.trim() == MARKER_HEADER }
    }

    fun ownerId(env: EnvReader): String = UserHome.dir(env).toAbsolutePath().normalize().toString()

    fun parseOwners(lines: List<String>): Set<String> = lines
        .map(String::trim)
        .filter { it.startsWith(OWNER_PREFIX) }
        .mapNotNull { it.removePrefix(OWNER_PREFIX).trim().takeIf(String::isNotBlank) }
        .toSet()

    fun format(systemScope: Boolean, owners: Set<String>): String = buildString {
        appendLine(MARKER_HEADER)
        appendLine("scope=${if (systemScope) "system" else "user"}")
        owners.sorted().forEach { owner -> appendLine("$OWNER_PREFIX$owner") }
    }

    fun ensureSystemOwner(appDir: Path, systemScope: Boolean, env: EnvReader): Boolean {
        val marker = appDir.resolve(BUNDLE_CONTENTS).resolve(BUNDLE_MANAGED_MARKER)
        val existing = if (systemScope) readLines(marker)?.let(::parseOwners) else null
        val owner = ownerId(env)
        val needsAdd = existing != null && owner !in existing
        if (needsAdd) {
            MacAppStaging.writeStagedFile(
                marker,
                format(systemScope = true, existing + owner),
                sharedReadable = true,
            )
        }
        return needsAdd
    }

    fun isManagedDesktopFile(file: Path): Boolean {
        if (!MacAppBundleFiles.isRealFile(file)) return false
        return Cancellables.runCatchingBestEffort { Files.readString(file).contains(BUNDLE_MANAGED_COMMENT) }
            .onFailure { failure -> HandledFailures.record("desktop.launchers.read_desktop_file", failure) }
            .getOrDefault(false)
    }

    fun removeLinuxDesktop(target: Path): Boolean =
        MacAppBundleFiles.isRealFile(target) && isManagedDesktopFile(target) && Files.deleteIfExists(target)

    fun realPathOrSelf(path: Path): Path = Cancellables.runCatchingBestEffort {
        if (Files.exists(path)) path.toRealPath() else path.toAbsolutePath().normalize()
    }.onFailure { failure ->
        HandledFailures.record("desktop.launchers.real_path", failure)
    }.getOrDefault(path.toAbsolutePath().normalize())

    fun isSameLocation(first: Path, second: Path): Boolean {
        val normFirst = first.toAbsolutePath().normalize()
        val normSecond = second.toAbsolutePath().normalize()
        val parentA = normFirst.parent?.let(::realPathOrSelf)
        val sameParent = parentA != null && parentA == normSecond.parent?.let(::realPathOrSelf)
        val sameAlias = normFirst == normSecond || (sameParent && normFirst.fileName == normSecond.fileName)
        return when {
            sameAlias -> true
            !Files.exists(normFirst, LinkOption.NOFOLLOW_LINKS) ||
                !Files.exists(normSecond, LinkOption.NOFOLLOW_LINKS) -> false
            else -> Cancellables.runCatchingBestEffort { Files.isSameFile(normFirst, normSecond) }
                .onFailure { failure -> HandledFailures.record("desktop.launchers.same_file", failure) }
                .getOrDefault(true)
        }
    }

    /** Applies [perms] on POSIX filesystems, surfacing permission failures rather than leaving 0600 temp files. */
    fun applyPosixPerms(path: Path, perms: Set<PosixFilePermission>) {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return
        Files.setPosixFilePermissions(path, perms)
    }

    /** Recursively deletes an isolated directory tree without following symlinks at any level. */
    fun deleteTreeNoFollow(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}

private const val MARKER_HEADER = "managed by splice"
private const val OWNER_PREFIX = "owner="
