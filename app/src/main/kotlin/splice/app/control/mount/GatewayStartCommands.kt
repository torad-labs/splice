package splice.app.control.mount

import splice.app.control.LiveBooks
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.DOOR_SEGMENT
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.ServedModel
import splice.sessions.http.teams.GatewaySelection
import splice.sessions.http.teams.StartCommand
import splice.sessions.http.teams.StartCommands
import splice.storage.config.InstallPaths
import java.nio.file.Files

internal fun interface GatewayStartModels {
    suspend operator fun invoke(): DesktopLineup?
}

/** The same served terminal rows as /api/gateway, resolved only on an explicit launch or move.
 *  A selector names the provider too: never substitute another provider serving the same upstream id. */
internal class GatewayStartCommands(
    private val legacy: HeadStartCommands,
    private val books: LiveBooks,
    private val paths: InstallPaths = InstallPaths(),
    private val lineup: GatewayStartModels,
) : StartCommands by legacy {
    override suspend fun forSelection(head: String, model: String?, session: String?): StartCommand {
        if (head != DOOR_SEGMENT) return legacy.forHead(head)
        val current = lineup() ?: return StartCommand.Refused("The gateway is starting. Retry the selection.")
        val served = DoorCatalog(current).served
        val target = served.firstOrNull { item -> item.rows.any { it.model == model } }
            ?: return StartCommand.Refused("Choose a model from the current terminal gateway list in splice claude.")
        return GatewayProgram(paths).launch(selection(target, served, session))
    }

    private fun selection(target: ServedModel, served: List<ServedModel>, session: String?): GatewaySelection {
        val names = target.rows.mapTo(mutableSetOf()) { it.model }
        // A bare id last served on another provider is not this choice, even if that provider is now hidden.
        val last = session?.let(books::servedBy)
        val sameProvider = last?.let { it.key == target.provider.booksKey }
        if (sameProvider ?: served.none { it !== target && it.canonicalId == target.canonicalId }) {
            names.add(target.canonicalId)
        }
        if (sameProvider ?: served.none { it !== target && it.gatewayId == target.gatewayId }) {
            names.add(target.gatewayId)
        }
        return GatewaySelection(target.provider.booksKey, names)
    }
}

/** The direct launcher, independent of which lane plain claude uses or which shortcuts are installed. */
internal class GatewayProgram(private val paths: InstallPaths) {
    fun launch(selection: GatewaySelection? = null): StartCommand {
        val shim = paths.shareDir.resolve("splice-launch")
        if (!Files.isExecutable(shim)) {
            return StartCommand.Refused(
                "The gateway launcher is missing or not executable. Reinstall Splice with install.sh.",
                "install.sh",
            )
        }
        val argv = buildList {
            add("env")
            paths.launcherProfile.forEach { (name, value) -> add("$name=$value") }
            add("SPLICE_HEAD=$CLAUDE_SPLICE_COMMAND")
            add(shim.toString())
        }
        return StartCommand.Ready(argv, selection)
    }
}
