// NEW: V4-129 — the DTOs, read seams and outcome types WrappedHead.kt's orchestration is built on,
// split out the same way ClaudeMaterializeTypes.kt carries ClaudeConfigMaterializer's DTOs
// (concentration: a god file is relative to its neighbours, and this package's files already keep
// data shapes separate from the class that acts on them). Same-package FQCNs are unchanged.
package splice.client.wrap

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.client.Keys
import splice.client.SessionHelpers
import splice.core.process.LaunchMarker
import java.nio.file.Path
import java.nio.file.Paths

/** Which claude a launch execs, decided from the wrap record in ONE read. There is no nullable answer that could
 *  mean "bare `claude`" while the shim stands in for it: every consumer branches on all three. */
public sealed class ClaudeToRun {
    /** Not wrapped: bare `claude` resolves through PATH to the real one, byte-identical to every launch before wrap. */
    public data object ThroughPath : ClaudeToRun()

    /** Wrapped: the real absolute binary, because bare `claude` on PATH IS the shim and would exec itself. */
    public data class Wrapped(val path: String) : ClaudeToRun()

    /** `claude` is the shim and the record cannot name the real binary: running bare `claude` would run the shim
     *  again. [reason] names the file and what is wrong with it. */
    public data class Refused(val reason: String) : ClaudeToRun()
}

/** [splice.launch.recipe.LaunchService]'s read seam, read once per launch (never cached: wrap and unwrap can flip
 *  between two requests) and acted on where argv[0] is chosen. */
public fun interface WrapStateRead {
    public fun claude(): ClaudeToRun
}

/** What the wrap state file holds. Absent is a wrap never made (or already undone); [Unreadable] is a file that
 *  is there and cannot be used. Only the first is "not wrapped": the second says nothing about whether the shim
 *  stands in for `claude`, so it is never read as absence. */
public sealed class StoredWrap {
    public abstract val state: WrapState?

    public data class Absent(val file: Path) : StoredWrap() {
        override val state: WrapState? = null
    }

    public data class Unreadable(val file: Path, val why: String) : StoredWrap() {
        override val state: WrapState? = null
    }

    public data class Present(override val state: WrapState) : StoredWrap()

    /** The file and what is wrong with it, for a message; null when the wrap is present. */
    public fun problem(): String? = when (this) {
        is Absent -> "wrap state $file is missing"
        is Unreadable -> "wrap state $file $why"
        is Present -> null
    }
}

/** The one fact [splice.launch.recipe.LaunchService] must read on every launch (see WrappedHead.kt's
 *  header) — written to and read from a file by [WrapStateStore], never held in memory. */
public data class WrapState(
    val realBinaryPath: String,
    /** What the command path's link pointed at before the wrap; blank when nothing was there (a Claude Code installed
     *  elsewhere on PATH), which unwrap restores by removing the link. */
    val shadowedSymlinkTarget: String,
    val shimPath: String,
    /** Only a wrap made before V4-445 records these: it copied the operator's settings.json and .claude.json
     *  aside before rewriting them, and unwrap puts them back. A wrap now writes neither, so both are blank. */
    val settingsBackupPath: String,
    val claudeJsonBackupPath: String,
    val wrappedAtEpochMillis: Long,
)

/** V4-129 review: one launch THROUGH the wrapped default `claude` command ([WrappedHead.launchThrough]): the
 *  vanilla config dir the launch READS its transcripts from (a bounded `-c`, a named `-r`). Only [WrappedHead]
 *  makes one. V4-445: the launch WRITES nothing there and does not name it as CLAUDE_CONFIG_DIR: Claude Code
 *  reads its global state from ~/.claude.json only while that variable is unset (from
 *  $CLAUDE_CONFIG_DIR/.claude.json when it is set), so naming the dir hid the operator's mcpServers, projects
 *  and account behind a fresh file. The head's settings ride the launch as a `--settings` overlay instead. */
public class WrappedLaunch internal constructor(public val configDir: Path) {
    /** Clear an inherited splice head's root, but retain an operator's custom vanilla root. */
    public fun configRootUnsets(inherited: String?, headDirs: List<Path>): List<String> {
        val path = inherited?.let(Paths::get) ?: return emptyList()
        val isHead = path.isAbsolute && headDirs.any { it.toAbsolutePath().normalize() == path.normalize() }
        return if (isHead) listOf("CLAUDE_CONFIG_DIR") else emptyList()
    }

    /** The `--settings` JSON a wrapped launch hands Claude Code in place of a materialized settings.json: the head's
     *  status line, and no model list (head-catalog, Nov 19, 2026: the one list is the Splice gateway's). An empty
     *  [statuslineCommand], a command on a team's server, leaves the person's own status line. The client
     *  merges it over the operator's own settings for this run only, so nothing is written to
     *  ~/.claude/settings.json and a plain `claude` afterwards reads the file it always read. [marked] adds
     *  splice's launch mark (LaunchMarker), which a launch on macOS carries. [helpers] are the `apiKeyHelper` of a
     *  head that checks the turn key (key rotation, Oct 26) and the `otelHeadersHelper` of a command whose server relays
     *  its telemetry (server mode, F8): with no settings.json written, the overlay is the one place the session can
     *  read them from. [hooks] are the head's hooks by event, its startup hook (round 6 of #247),
     *  which Claude Code runs beside the operator's own. */
    public fun settingsOverlay(
        statuslineCommand: String,
        marked: Boolean = false,
        helpers: SessionHelpers = SessionHelpers(),
        hooks: Map<String, List<JsonObject>> = emptyMap(),
    ): String =
        buildJsonObject {
            helpers.writeInto(this)
            if (statuslineCommand.isNotEmpty()) {
                putJsonObject(Keys.STATUS_LINE) {
                    put("type", "command")
                    put("command", statuslineCommand)
                    put("padding", 0)
                    put(Keys.STATUS_LINE_REFRESH, Keys.STATUS_LINE_REFRESH_S)
                }
            }
            if (marked) put(LaunchMarker.SPLICE_LAUNCH_KEY, true)
            if (hooks.isNotEmpty()) put(Keys.HOOKS, JsonObject(hooks.mapValues { (_, entries) -> JsonArray(entries) }))
        }.toString()
}

public data class ClaudeHeadStatus(
    public val mode: String, // "separate" | "wrapped"
    public val resolvesTo: String?,
    public val shimPath: String,
    public val realBinaryPath: String?,
) {
    /** True when `claude` on PATH is currently wrapped by Splice's launcher shim. */
    public val isWrapped: Boolean get() = mode == "wrapped"
}

public sealed class WrapResult {
    public data class Ok(val status: ClaudeHeadStatus) : WrapResult()

    public data class Refused(val reason: String) : WrapResult()
}

public sealed class UnwrapResult {
    public data class Ok(val status: ClaudeHeadStatus) : UnwrapResult()
    public data class Refused(val reason: String) : UnwrapResult()
}

/** What [WrappedHead.reconcile] found. */
public sealed class ReconcileResult {
    /** Nothing is wrapped, so there is nothing to keep wrapped. */
    public data object NotWrapped : ReconcileResult()

    /** `claude` is still the shim and the recorded real binary is there. */
    public data object Intact : ReconcileResult()

    /** The updater re-pointed `claude`, or deleted the recorded binary: the state now names [realBinaryPath],
     *  and `claude` is the shim again. */
    public data class Rewrapped(val realBinaryPath: String) : ReconcileResult()

    /** Something is not settled and is left as it is: an update in the middle of its swap, a `claude` that is
     *  not a symlink, a missing shim. [reason] says which; the next event or tick tries again. */
    public data class Waiting(val reason: String) : ReconcileResult()
}
