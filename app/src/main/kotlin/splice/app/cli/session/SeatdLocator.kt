// NEW: locates the `seatd` binary in Splice's managed seatd store first, then PATH and binDir.
package splice.app.cli.session

import splice.core.config.InstallPaths
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal const val SEATD_BINARY_NAME: String = "seatd"

internal const val SEATD_MISSING_MESSAGE: String =
    "seatd is not installed; run 'splice setup --update' or 'splice desktop on' to install it"

internal interface SeatdLocator {
    fun find(): Path?
}

/** Resolves `seatd` from Splice's managed seatd store first, then PATH and the user's bin folder. */
internal class DefaultSeatdLocator(
    private val env: EnvReader = EnvReader(System::getenv),
) : SeatdLocator {

    override fun find(): Path? {
        val paths = InstallPaths(envReader = env)
        return findInManagedRoot(paths) ?: findOnPath(paths)
    }

    private fun findInManagedRoot(paths: InstallPaths): Path? {
        val root = paths.seatdRoot
        val pinnedDir = paths.desktopPipe?.parent
        val pinnedCandidates = if (pinnedDir != null) {
            listOf(pinnedDir.resolve(SEATD_BINARY_NAME), pinnedDir.resolve(BIN_SUBDIR).resolve(SEATD_BINARY_NAME))
        } else {
            emptyList()
        }
        val direct = pinnedCandidates + listOf(root.resolve(SEATD_BINARY_NAME))
        return direct.firstOrNull(::isExecutableFile) ?: findInVersionSubdirs(root)
    }

    private fun findInVersionSubdirs(root: Path): Path? {
        if (!Files.isDirectory(root)) return null
        val subdirs = try {
            Files.list(root).use { stream ->
                stream.filter(Files::isDirectory)
                    .sorted(compareByDescending<Path> { it.fileName?.toString().orEmpty() })
                    .toList()
            }
        } catch (failure: IOException) {
            HandledFailures.record("cli.seatd_locator.list_versions", failure)
            emptyList()
        }
        return subdirs.firstNotNullOfOrNull { dir ->
            listOf(dir.resolve(SEATD_BINARY_NAME), dir.resolve(BIN_SUBDIR).resolve(SEATD_BINARY_NAME))
                .firstOrNull(::isExecutableFile)
        }
    }

    private fun findOnPath(paths: InstallPaths): Path? {
        val pathEntries = env("PATH")
            ?.split(File.pathSeparator)
            ?.filter(String::isNotBlank)
            ?.map { Path.of(it).resolve(SEATD_BINARY_NAME) }
            .orEmpty()
        val candidates = pathEntries + listOf(paths.binDir.resolve(SEATD_BINARY_NAME))
        return candidates.firstOrNull(::isExecutableFile)
    }

    private fun isExecutableFile(path: Path): Boolean =
        Files.isRegularFile(path) && Files.isExecutable(path)
}

private const val BIN_SUBDIR = "bin"
