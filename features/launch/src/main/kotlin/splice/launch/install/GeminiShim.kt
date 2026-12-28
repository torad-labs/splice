// A profile that swaps Claude Code by name can select this shim for Antigravity. install --all, setup update and
// upgrade aftercare share one writer. The versioned companion is never resolved through the session's PATH.
package splice.launch.install

import splice.client.wrap.UNWRAPPED_CLAUDE
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.topology.gateway.GatewaySelectorPrefixes
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.config.InstallPaths
import splice.storage.install.SeatdOnMachine
import splice.storage.io.SecureFile
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/** How to restore Gemini Code without changing the gateway. */
public const val GEMINI_CODE_HELP: String = "Gemini in the Code tab needs seatd-pipe --agy and the managed launcher. " +
    "Run splice doctor, set [desktop] code_launcher = \"managed\", then run " +
    "SPLICE_SEATD=yes splice setup --update and reopen Desktop. " +
    "Other Code models and Gemini in Chat, Cowork and Projects still work without seatd."

/** One selector and one missing-companion policy for both the managed wrapper and the by-name shim. */
public class GeminiCode(paths: InstallPaths) {
    public val variables: Map<String, String> = mapOf(
        "splice_bin" to paths.binDir.resolve("splice").toAbsolutePath().toString(),
        "splice_share" to paths.shareDir.toAbsolutePath().toString(),
        "gemini_prefix" to GatewaySelectorPrefixes.canonical(McpHarness.AGY.definition.wire),
        "gemini_help" to GEMINI_CODE_HELP,
    )

    public val route: String get() = checkNotNull(javaClass.getResource("/gemini-route.sh")).readText()
}

/** What laying the shim did. */
public sealed class GeminiShimLaid {
    /** The shim already held these bytes. */
    public data object Current : GeminiShimLaid()

    /** The shim was written at [path]. */
    public data class Written(val path: Path) : GeminiShimLaid()

    /** The write failed for [why]; nothing else changed. */
    public data class Failed(val why: String) : GeminiShimLaid()
}

/** The Antigravity shim under [env]'s home, for [pipe] when it is installed. */
public class GeminiShim(
    private val env: EnvReader,
    private val pipe: Path? = null,
) {
    /** Where the shim lives: `~/.local/lib/splice/gemini/claude`, as install.sh lays it. */
    public fun path(): Path = UserHome.dir(env).resolve(LIB_DIR).resolve(GEMINI_DIR).resolve(SHIM)

    /** Whether this version's shim is present with its intended content and mode. */
    public fun current(): Boolean =
        Cancellables.runCatchingBestEffort {
            Files.isRegularFile(path(), LinkOption.NOFOLLOW_LINKS) &&
                Files.getPosixFilePermissions(path()) == EXECUTABLE && Files.readString(path()) == text()
        }.onFailure { HandledFailures.record("launch.gemini_shim.current", it) }.getOrDefault(false)

    /** Lays the shim when it is missing or holds other bytes, atomically, 0755. Never throws. */
    public fun lay(): GeminiShimLaid {
        if (current()) return GeminiShimLaid.Current
        val shim = path()
        return Cancellables.runCatchingBestEffort {
            SecureFile.writeAtomic(shim, text(), EXECUTABLE)
            GeminiShimLaid.Written(shim)
        }.getOrElse { GeminiShimLaid.Failed(SafeFailureText.render(it)) }
    }

    private fun text(): String = buildString {
        appendLine("#!/bin/sh")
        val resolvedPipe = pipe ?: SeatdOnMachine(env).launcherPipe()
        val paths = InstallPaths(envReader = env)
        val fallbackPipe = paths.desktopPipe?.takeIf { pipe == null && it != resolvedPipe }
        val state = TopologyStatePaths(env).current().stateDir
        val code = GeminiCode(paths)
        appendLine("pipe=${resolvedPipe?.let(::word).orEmpty()}")
        appendLine("fallback_pipe=${fallbackPipe?.let(::word).orEmpty()}")
        appendLine("seatd_bin_dir=")
        appendLine("SPLICE_STATE_DIR=${word(state)}")
        for ((name, value) in code.variables) appendLine("$name='${value.replace("'", "'\\''")}'")
        append(code.route)
        appendLine("if [ -n \"\$gemini_env_model\" ]; then set -- \"--model=\$gemini_env_model\" \"\$@\"; fi")
        appendLine("if [ -n \"\$active_pipe\" ]; then exec \"\$active_pipe\" --agy \"\$@\"; fi")
        val layout = InstallLayout()
        appendLine("local_claude=${word(layout.localBin(env).resolve("claude"))}")
        appendLine("splice_launcher=${word(layout.launchShimPath(env))}")
        appendLine("unwrapped=${word(state.resolve(UNWRAPPED_CLAUDE))}")
        append(checkNotNull(Thread.currentThread().contextClassLoader.getResource("gemini-fallback.sh")).readText())
    }

    private fun word(path: Path): String = "'" + path.toAbsolutePath().toString().replace("'", "'\\''") + "'"
}

private const val LIB_DIR = ".local/lib/splice"
private const val GEMINI_DIR = "gemini"
private const val SHIM = "claude"

// install.sh's chmod 0755.
private val EXECUTABLE = setOf(
    PosixFilePermission.OWNER_READ,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_EXECUTE,
)
