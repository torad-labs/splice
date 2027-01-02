// NEW: `splice upgrade --check` (spec §5): the newest published release beside the
// installed one, read the way the console's Check reads it (UpgradeChecks) on splice.toml's update channel, with nothing
// staged, activated or restarted.
package splice.lifecycle.upgrade

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.storage.install.ReleaseOrder

internal class UpgradeCheckLine(
    private val output: TerminalOutput,
    private val env: EnvReader,
    private val channel: AutoUpdateSettings,
) {
    /** The release this machine is on. */
    fun installed(): String = UpgradeLayout(env).installedVersion()

    /** The newest published release, or null when it could not be read. */
    fun latest(): String? = newest().latest

    private fun newest(): UpgradeSnapshot = when (val checked = UpgradeChecks(env, settings = channel).check()) {
        is UpgradeCheckOutcome.Done -> checked.snapshot
    }

    /** One line saying what is installed and what is newest; false when the newest release could not be read. */
    fun answer(): Boolean {
        val installed = installed()
        val snapshot = newest()
        val latest = snapshot.latest
        if (latest == null) {
            output.line("splice upgrade --check: the newest release was not read (${snapshot.reason})")
            return false
        }
        output.line(
            if (ReleaseOrder(latest) > ReleaseOrder(installed)) {
                "$latest is newer than the installed $installed; run: splice upgrade"
            } else {
                "$installed is installed, and the newest release is $latest"
            },
        )
        return true
    }
}
