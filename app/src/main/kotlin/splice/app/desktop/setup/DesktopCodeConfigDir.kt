// NEW: issue #1001. The Claude Code folder of Desktop Code sessions on the door, as splice.toml's
// `[desktop] code_config_dir` states it. The launcher is rewritten whole each time it is laid, by the daemon and by
// `splice launch claude-desktop` alike, so a line a gateway added to it by hand was gone the next time the app
// opened. Read from splice.toml at every lay, the folder is in each rewrite, whoever lays it.
package splice.app.desktop.setup

import splice.core.config.UserHome
import splice.core.topology.desktop.DesktopToml
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.topology.TopologyLoader
import java.io.IOException
import java.nio.file.Files

internal class DesktopCodeConfigDir(private val env: EnvReader = EnvReader(System::getenv)) {
    /** The folder as the launcher exports it, a leading `~` being this home; empty when splice.toml states none,
     *  states one that cannot run (the daemon refuses boot on that finding), or cannot be read. */
    fun path(): String =
        written()?.let { UserHome.declared(it, UserHome.dir(env)) }?.toString().orEmpty()

    /** The folder as splice.toml writes it. */
    private fun written(): String? {
        val file = TopologyLoader.configPath(env)
        if (!Files.isRegularFile(file)) return null
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.codeConfigDir.readConfig", failure)
            return null
        }
        return DesktopToml.split(text).read.config.codeConfigDir
    }
}
