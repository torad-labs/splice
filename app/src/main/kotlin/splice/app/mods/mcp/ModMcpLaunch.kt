package splice.app.mods.mcp

import splice.client.mcp.OwnMcpLaunch
import splice.client.mcp.OwnMcpServers
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.core.mcp.McpSharing
import splice.core.util.LogSink
import splice.launch.LaunchRecipe
import splice.modes.api.ModeCaller
import splice.mods.sessions.ModLaunches
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

// The caller a Mod's entry names. A Mod's server asks only whether it is Claude Desktop.
private const val MOD_CALLER = "model"

/**
 * Like the peer server, a Mod belongs to one launch, not every process on a head. The completed recipe is
 * the first place its daemon-issued owner and validated opt-outs are available together. Leave the shared
 * JAR Mode config alone: two concurrent launches on the same head may have chosen different Mods, or run in
 * different projects, whose archives reach their own project's launches alone.
 */
internal class ModMcpLaunch(
    private val servers: ModMcp,
    private val launches: ModLaunches,
    private val sharing: McpSharing,
    private val state: Path,
    private val log: LogSink,
) {
    /** [recipe] with the servers of the launch's own project's archives that are on for [head] and [caller], and of the
     *  Mods it did not opt out of. [head] is empty for `claude` on the door, which runs none. */
    fun added(recipe: LaunchRecipe, head: String = "", caller: ModeCaller = ModeCaller.DOOR): LaunchRecipe {
        val launch = recipe.env[FOREGROUND_OWNER_ENV]?.let(launches::stored)?.launch ?: return recipe
        val off = launch.settings.modsOff
        val mods = servers.modNames(MOD_CALLER, launch.cwd).filterNot(off::suppresses)
        val archives = servers.archiveNames(launch.cwd, head, caller)
        return naming(mods, "", MOD_CALLER, naming(archives, head, caller.wire, recipe))
    }

    private fun naming(names: List<String>, head: String, caller: String, recipe: LaunchRecipe): LaunchRecipe {
        if (names.isEmpty()) return recipe
        val launch = OwnMcpLaunch(OwnMcpServers { _, _ -> names }, sharing, directory(names), log)
        val args = recipe.argv.drop(1)
        return recipe.copy(argv = launch.added(recipe.argv.take(1), head, caller, args) + args)
    }

    /** Only the roster controls which file is shared. Neither a session id nor an owner goes into argv. */
    private fun directory(names: List<String>): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(names.joinToString(",").toByteArray())
        return state.resolve("mod-mcp").resolve(HexFormat.of().formatHex(digest))
    }
}
