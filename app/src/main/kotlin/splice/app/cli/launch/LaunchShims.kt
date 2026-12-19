// NEW: locates Splice's launch shim and checks whether `claude` on PATH resolves to it.
package splice.app.cli.launch

import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.config.InstallPaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal interface ShimLocator {
    fun expectedPath(): Path

    fun find(): Path?

    /** True when `claude` resolved on PATH is Splice's launch shim, so `--provider claude` keeps seatd's profile. */
    fun claudeOnPathIsSplice(): Boolean
}

internal class DefaultShimLocator(
    private val env: EnvReader = EnvReader(System::getenv),
) : ShimLocator {
    override fun expectedPath(): Path = InstallPaths(envReader = env).shareDir.resolve(LAUNCH_SHIM_FILE)

    override fun find(): Path? = expectedPath().takeIf(Files::isRegularFile)

    override fun claudeOnPathIsSplice(): Boolean {
        val shim = find() ?: return false
        val paths = InstallPaths(envReader = env)
        val pathEntries = env("PATH")
            ?.split(File.pathSeparator)
            ?.filter(String::isNotBlank)
            ?.map { Path.of(it).resolve(CLAUDE_BIN_NAME) }
            .orEmpty()
        val firstClaude = (pathEntries + listOf(paths.binDir.resolve(CLAUDE_BIN_NAME)))
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?: return false
        return try {
            Files.isSameFile(firstClaude, shim)
        } catch (failure: IOException) {
            HandledFailures.record("cli.launch_shims.compare_claude_bin", failure)
            false
        }
    }
}

private const val LAUNCH_SHIM_FILE = "splice-launch"
private const val CLAUDE_BIN_NAME = "claude"
