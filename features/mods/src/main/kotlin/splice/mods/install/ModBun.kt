package splice.mods.install

import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.storage.config.InstallPaths
import splice.storage.install.SeatdOnMachine
import splice.storage.io.PathProbe
import splice.storage.process.ExecutablePath
import java.nio.file.Path

internal const val BUN_NOT_FOUND: String = "Bun not found"
internal const val BUN_BE_BUN_ENV: String = "BUN_BE_BUN"

/** Resolved Bun-compatible runtime for launching a mod and any extra environment variables it requires. */
internal data class ModBunRuntime(
    public val executable: Path,
    public val env: Map<String, String> = emptyMap(),
)

/** CLI records its Bun at install time; the daemon can also discover one (or fall back to seatd-pipe) later. */
internal class ModBun(private val env: EnvReader = EnvReader(System::getenv)) {
    public fun atInstall(): Path? =
        path(env("SPLICE_BUN"))?.toAbsolutePath()?.normalize()
            ?: onPath("bun")
            ?: seatdPipe()

    public fun forRun(recorded: String?): Path? = runtimeFor(recorded)?.executable

    public fun runtimeFor(recorded: String?): ModBunRuntime? {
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

    public fun missing(name: String): String =
        "Bun was not found (checked the install record, SPLICE_BUN, PATH, ~/.bun/bin/bun and seatd-pipe). " +
            "Install Bun from https://bun.sh or seatd via `splice setup --update`, then run splice mod enable $name. " +
            "To point Splice to Bun explicitly: SPLICE_BUN=/path/to/bun splice mod install <folder-or-tarball>."

    private fun seatdPipe(): Path? {
        val home = UserHome.dir(env)
        val installPaths = InstallPaths(envReader = env)
        val found = SeatdOnMachine(env).find()
        val candidates = listOfNotNull(
            found?.pipe,
            found?.seatd,
            installPaths.desktopPipe,
            home.resolve(".local/lib/splice/seatd/$SEATD_PIPE_NAME"),
            home.resolve(".local/lib/seatd/$SEATD_PIPE_NAME"),
            installPaths.binDir.resolve(SEATD_PIPE_NAME),
        )
        return candidates.firstNotNullOfOrNull(::executable) ?: onPath(SEATD_PIPE_NAME)
    }

    private fun isSeatdBinary(path: Path): Boolean =
        path.fileName?.toString() in SEATD_BINARY_NAMES

    private fun onPath(binary: String): Path? = ExecutablePath().find(binary, env)?.toAbsolutePath()?.normalize()

    private fun executable(path: Path?): Path? =
        path?.takeIf(ExecutablePath()::isProgram)?.toAbsolutePath()?.normalize()

    private fun path(raw: String?): Path? = raw?.takeIf(String::isNotBlank)?.let(PathProbe::spelled)
}

private const val SEATD_PIPE_NAME = "seatd-pipe"
private val SEATD_BINARY_NAMES = setOf("seatd-pipe", "seatd")
