// NEW: Oct 11, 2026 — code mode work as a kept store Settings > Your data counts and clears: each head's
// durable store under `heads/<key>/code-mode` and any legacy per-head file beside the state dir, including
// heads that have left splice.toml.
// W3-Cleanup: routes census, age-trim, and clear through repository-level CodeModeKeptStore operations for
// open heads and CodeModeClosedStore for closed heads instead of walking/unlinking live files directly.
package splice.app.control.kept

import splice.codemode.bridge.state.kept.CodeModeClosedStore
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class CodeModeKept(
    private val paths: StatePaths,
    private val liveStores: CodeModeLiveStores = NoLiveCodeModeStores(),
) : KeptStore {
    override fun held(): StoreHeld {
        val counts = stores().map { it.census() }
        return StoreHeld(
            counts.sumOf { it.files },
            counts.sumOf { it.bytes },
            counts.mapNotNull { it.oldestMs }.minOrNull(),
        )
    }

    override fun clear(): String? = runAll("code mode work") { it.clear() }

    /** Trims durable code-mode state older than [momentMs] across live and closed heads. */
    fun trimBefore(momentMs: Long): String? = runAll("code_mode") { it.trimBefore(momentMs) }

    private inline fun runAll(label: String, action: (CodeModeKeptStore) -> Unit): String? {
        val listed = Cancellables.runCatchingCancellable { stores() }
            .getOrElse { return "$label: ${SafeFailureText.render(it)}" }
        return listed.mapNotNull { store ->
            Cancellables.runCatchingCancellable { action(store) }.exceptionOrNull()?.let {
                "$label: ${SafeFailureText.render(it)}"
            }
        }.firstOrNull()
    }

    /** Every live open head's repository plus a closed-store handle for each closed head on disk. */
    private fun stores(): List<CodeModeKeptStore> {
        val open = liveStores.open()
        val closedKeys = (headKeysOnDisk() + legacyKeysOnDisk()) - open.keys
        val closed = closedKeys.sorted().map { key ->
            CodeModeClosedStore(
                dir = paths.headsDir.resolve(key).resolve(CODE_MODE_DIR),
                legacyFile = paths.stateDir.resolve("$key$CODE_MODE_STATE_SUFFIX"),
            )
        }
        return open.values.toList() + closed
    }

    private fun headKeysOnDisk(): Set<String> = children(paths.headsDir)
        .filter { Files.exists(it.resolve(CODE_MODE_DIR), NOFOLLOW_LINKS) }
        .mapTo(HashSet()) { it.fileName.toString() }

    private fun legacyKeysOnDisk(): Set<String> = children(paths.stateDir)
        .map { it.fileName.toString() }
        .filter { it.endsWith(CODE_MODE_STATE_SUFFIX) }
        .mapTo(HashSet()) { it.removeSuffix(CODE_MODE_STATE_SUFFIX) }

    private fun children(dir: Path): List<Path> =
        if (Files.isDirectory(dir)) Files.list(dir).use { it.toList() } else emptyList()
}
