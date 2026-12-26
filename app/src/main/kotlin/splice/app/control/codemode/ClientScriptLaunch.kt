package splice.app.control.codemode

import splice.client.desktop.GATEWAY_BASE_URL
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.desktop.DOOR_PATH
import splice.desktop.setup.ClientScriptMod
import splice.launch.LaunchRecipe
import java.io.IOException

/** Whether any provider here runs Code Mode now. */
internal fun interface CodeModeServed {
    fun any(): Boolean
}

/**
 * Loads the mod that runs GPT's scripts into terminal sessions on this daemon's door. A session on another machine's
 * door goes without it: the mod asks this daemon for the script's steps, and that machine holds them. So does every
 * session while no provider here runs Code Mode.
 */
internal class ClientScriptLaunch(
    private val mod: ClientScriptMod,
    private val port: Int,
    private val on: Boolean,
    private val codeMode: CodeModeServed,
    private val log: LogSink,
) {
    fun added(recipe: LaunchRecipe): LaunchRecipe {
        val here = recipe.env[GATEWAY_BASE_URL] == "http://127.0.0.1:$port$DOOR_PATH"
        val wanted = on && here && codeMode.any()
        if (!wanted || !laid()) return recipe
        return recipe.copy(argv = recipe.argv.take(1) + mod.launch.words + recipe.argv.drop(1))
    }

    /** Without the mod a session runs scripts the way every other client does, so a failed write stops no launch. */
    private fun laid(): Boolean = try {
        mod.lay(port)
        true
    } catch (failure: IOException) {
        HandledFailures.record("client_scripts.lay_mod", failure)
        log("[code-mode] a terminal session starts without the script mod: ${LogSafe.str(failure.toString())}\n")
        false
    }
}
