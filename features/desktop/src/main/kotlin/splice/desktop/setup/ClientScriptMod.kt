package splice.desktop.setup

import splice.launch.recipe.ScriptModWords
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey

/** The Claude Code mod that runs a GPT script's tool calls inside the session (`[daemon] client_scripts`), laid in
 *  splice's state folder. A Desktop Code session and a terminal session on the door load it as they start. */
public class ClientScriptMod(private val paths: StatePaths) {
    /** The folder, and the words that load it. */
    public val launch: ScriptModWords = ScriptModWords(paths.stateDir)
    private val assets = ModAssets("splice-scripts")

    public fun lay(port: Int) {
        val values = mapOf(
            "@steps@" to "http://127.0.0.1:$port/hooks/scripts",
            "@auth_file@" to TurnKey(MgmtKey(paths)).headerFile().toAbsolutePath().toString(),
        )
        assets.lay(launch.folder, values)
    }
}
