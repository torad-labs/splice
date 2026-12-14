package splice.app.mods.mcp

import splice.app.mods.sessions.ModLaunches
import splice.client.mcp.McpSharing
import splice.client.mcp.OwnMcpLaunch
import splice.client.mcp.OwnMcpServers
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.core.util.LogSink
import splice.launch.LaunchRecipe
import splice.launch.recipe.LaunchService
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Like the peer server, a Mod belongs to one launch, not every process on a head. The completed recipe is
 * the first place its daemon-issued owner and validated opt-outs are available together. Leave the shared
 * JAR Mode config alone: two concurrent launches on the same head may have chosen different Mods.
 */
internal class ModMcpLaunch(
    private val servers: ModMcp,
    private val launches: ModLaunches,
    private val sharing: McpSharing,
    private val state: Path,
    private val log: LogSink,
) {
    fun bind(service: LaunchService) {
        val peers = service.peerLaunch
        service.peerLaunch = LaunchService.PeerLaunch { caller, recipe ->
            val offered = added(recipe)
            peers?.attach(caller, offered) ?: offered
        }
    }

    fun added(recipe: LaunchRecipe): LaunchRecipe {
        val owner = recipe.env[FOREGROUND_OWNER_ENV]
        val off = owner?.let(launches::stored)?.launch?.settings?.modsOff
        if (off == null || off.all) return recipe
        val names = servers.modNames("model").filterNot(off::suppresses)
        if (names.isEmpty()) return recipe
        val launch = OwnMcpLaunch(OwnMcpServers { _, _ -> names }, sharing, directory(names), log)
        val args = recipe.argv.drop(1)
        val front = launch.added(recipe.argv.take(1), "", "model", args)
        return recipe.copy(argv = front + args)
    }

    /** Only the roster controls which file is shared. Neither a session id nor an owner goes into argv. */
    private fun directory(names: List<String>): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(names.joinToString(",").toByteArray())
        return state.resolve("mod-mcp").resolve(HexFormat.of().formatHex(digest))
    }
}
