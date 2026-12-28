package splice.app.control.mount

import splice.app.control.LiveBooks
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.core.topology.DOOR_SEGMENT
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.DoorModel
import splice.desktop.catalog.ServedModel
import splice.head.turn.LiveTurnsSource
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
    private val turns: LiveTurnsSource,
    private val paths: InstallPaths = InstallPaths(),
    private val lineup: GatewayStartModels,
) : StartCommands by legacy {
    override suspend fun forSelection(head: String, model: String?, session: String?): StartCommand {
        if (head != DOOR_SEGMENT) return legacy.forHead(head)
        val current = lineup() ?: return StartCommand.Refused("The gateway is starting. Retry the selection.")
        val served = DoorCatalog(current).served
        val target = served.firstOrNull { item -> item.rows.any { it.model == model } }
            ?: return StartCommand.Refused("Choose a model from the current terminal gateway list in splice claude.")
        val row = target.rows.first { it.model == model }
        val key = target.provider.booksKey
        val names = spellings(target, row, served, session)
        val active = session?.let { serving(it, served) }
        val matches = active?.let { (book, upstream) -> book == key && upstream == row.upstream }
        return GatewayProgram(paths).launch(GatewaySelection(key, names, matches))
    }

    /** A live request is newer than both the preceding assistant message and its billed account. */
    private fun serving(session: String, served: List<ServedModel>): Pair<String, String>? {
        val live = turns() ?: return null
        return served.map { it.provider.booksKey }.distinct().flatMap { key ->
            live.of(key)?.list().orEmpty().filter { it.session == session && !it.stopped }.map { key to it.model }
        }.distinct().singleOrNull()
    }

    private fun spellings(
        target: ServedModel,
        row: DoorModel,
        served: List<ServedModel>,
        session: String?,
    ): Set<String> {
        val sameProvider = session?.let(books::servedBy)?.let { it.key == target.provider.booksKey }
        val others = served.filter { it !== target }
        val aliases = setOf(row.upstream, target.pickerId(row))
        // A selector always names its own provider and window, even when a relay uses it as a raw id.
        return aliases.filterTo(mutableSetOf(row.model)) { id ->
            served.none { item -> item.rows.any { it.model == id } } &&
                (sameProvider ?: others.none { it.canonicalId == id || it.gatewayId == id })
        }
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
