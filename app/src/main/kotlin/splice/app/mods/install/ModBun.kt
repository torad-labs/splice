package splice.app.mods.install

import splice.core.config.InstallPaths
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.lifecycle.seatd.SeatdInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal const val BUN_NOT_FOUND = "Bun not found"
internal const val BUN_BE_BUN_ENV = "BUN_BE_BUN"

/** Resolved Bun-compatible runtime for launching a mod and any extra environment variables it requires. */
internal data class ModBunRuntime(
    val executable: Path,
    val env: Map<String, String> = emptyMap(),
)

/** CLI records its Bun at install time; the daemon can also discover one (or fall back to seatd-pipe) later. */
internal class ModBun(private val env: EnvReader = EnvReader(System::getenv)) {
    fun atInstall(): Path? =
        path(env("SPLICE_BUN"))?.toAbsolutePath()?.normalize()
            ?: onPath("bun")
            ?: seatdPipe()

    fun forRun(recorded: String?): Path? = runtimeFor(recorded)?.executable

    fun runtimeFor(recorded: String?): ModBunRuntime? {
        val recordedExe = executable(path(recorded))
        val standalone = recordedExe?.takeUnless(::isSeatdBinary)
            ?: executable(path(env("SPLICE_BUN")))?.takeUnless(::isSeatdBinary)
            ?: onPath("bun")
            ?: executable(UserHome.dir(env).resolve(".bun/bin/bun"))
        if (standalone != null) return ModBunRuntime(standalone)

        val fallback = executable(path(env("SPLICE_BUN")))
            ?: recordedExe
            ?: seatdPipe()
        return fallback?.let { ModBunRuntime(it, mapOf(BUN_BE_BUN_ENV to "1")) }
    }

    fun missing(name: String): String =
        "Bun was not found (checked the install record, SPLICE_BUN, PATH, ~/.bun/bin/bun and seatd-pipe). " +
            "Install Bun from https://bun.sh or seatd via `splice setup --update`, then run splice mod enable $name. " +
            "To point Splice to Bun explicitly: SPLICE_BUN=/path/to/bun splice mod install <folder-or-tarball>."

    private fun seatdPipe(): Path? {
        val home = UserHome.dir(env)
        val installPaths = InstallPaths(envReader = env)
        val installed = SeatdInstaller(env).installed()
        val candidates = listOfNotNull(
            installed?.path?.resolveSibling(SEATD_PIPE_NAME),
            installed?.path,
            installPaths.desktopPipe,
            home.resolve(".local/lib/splice/seatd/$SEATD_PIPE_NAME"),
            home.resolve(".local/lib/seatd/$SEATD_PIPE_NAME"),
            installPaths.binDir.resolve(SEATD_PIPE_NAME),
        )
        return candidates.firstNotNullOfOrNull(::executable) ?: onPath(SEATD_PIPE_NAME)
    }

    private fun isSeatdBinary(path: Path): Boolean =
        path.fileName?.toString() in SEATD_BINARY_NAMES

    private fun onPath(binary: String): Path? = env("PATH").orEmpty().splitToSequence(File.pathSeparatorChar)
        .filter(String::isNotEmpty)
        .mapNotNull { executable(path(it)?.resolve(binary)) }
        .firstOrNull()

    private fun executable(path: Path?): Path? = path?.takeIf { Files.isRegularFile(it) && Files.isExecutable(it) }
        ?.toAbsolutePath()?.normalize()

    private fun path(raw: String?): Path? = try {
        raw?.takeIf(String::isNotBlank)?.let(Path::of)
    } catch (failure: InvalidPathException) {
        HandledFailures.record("mods.bun.parse_path", failure)
        null
    }
}

private const val SEATD_PIPE_NAME = "seatd-pipe"
private val SEATD_BINARY_NAMES = setOf("seatd-pipe", "seatd")
