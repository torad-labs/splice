// NEW: `splice setup`'s automatic-updates question: `[daemon] auto_update`, which lets the daemon install a newer
// release itself (UpgradeAuto) on an install that install.sh laid. Asked only on an interactive setup, and only while
// splice.toml has never said it: an answer already written is the person's, and setup does not ask it again. A no
// writes nothing, since an absent auto_update already reads as off.
package splice.setup.wizard

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

/** [env] is setup's own, so the backup of splice.toml lands in the state folder that file names. */
internal class SetupAutoUpdate(private val prompts: SetupPrompts, private val env: EnvReader) {
    /** True when the person turned automatic updates on; false with no console or where the file already answers. */
    fun offer(path: Path): Boolean = askable(path) && prompts.frame.confirm(AUTO_UPDATE_QUESTION, false)

    /** Whether [offer] asks: a console, and a splice.toml that has never said auto_update. */
    fun askable(path: Path): Boolean = prompts.hasConsole() && held(path) == null

    fun summary(on: Boolean): List<String> =
        if (on) listOf("Automatic updates: on ([daemon] auto_update = true)") else emptyList()

    /** Writes `auto_update = true` under `[daemon]` when [on], changing nothing else in [path]. False on refusal. */
    fun save(path: Path, on: Boolean): Boolean {
        if (!on) return true
        val why = SetupDaemonOption(env).save(path, "setup.auto_update.save") { it.copy(autoUpdate = true) }
        why?.let {
            prompts.err.line("splice: automatic updates were not turned on ($it); set [daemon] auto_update = true")
        }
        return why == null
    }

    private fun held(path: Path): Boolean? = Cancellables.runCatchingBestEffort {
        if (Files.exists(path)) TopologyLoader.read(path).daemon.autoUpdate else null
    }.onFailure { HandledFailures.record("setup.auto_update.read_topology", it) }.getOrNull()
}

private const val AUTO_UPDATE_QUESTION =
    "Install new splice releases automatically? The daemon installs each one itself."
