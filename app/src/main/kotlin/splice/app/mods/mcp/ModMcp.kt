package splice.app.mods.mcp

import splice.app.desktop.DesktopRosterRefresh
import splice.app.modes.ModeMcp
import splice.app.modes.ModesNow
import splice.app.modes.PersonMcpNames
import splice.app.mods.run.ModRunner
import splice.app.mods.run.ModSurface
import splice.client.mcp.OwnMcpServers
import splice.control.mcp.inprocess.InProcessMcp
import splice.control.mcp.inprocess.InProcessMcpServer
import splice.modes.api.ModeCaller

/** The same live namespace for launch, Desktop's bridge and /mcp. User servers and JAR Modes keep their names. */
internal class ModMcp(
    private val runner: ModRunner,
    private val theirs: PersonMcpNames,
    modes: ModesNow,
) : InProcessMcp, OwnMcpServers {
    val jars = ModeMcp(modes)
    private val sessions = ModMcpSessions()

    override fun names(head: String, caller: String): List<String> =
        (jars.names(head, caller) + modNames(caller)).sorted()

    /** Re-publish Desktop's bridge when the active servers change, never for row invalidations. */
    suspend fun publishChanges(publisher: DesktopRosterRefresh, initial: List<String> = emptyList()) {
        var published = initial
        runner.rosterChanges.collect {
            val names = modNames(ModeCaller.DESKTOP.wire)
            if (names != published) {
                publisher.refresh()
                published = names
            }
        }
    }

    /** A project package reaches its own project's sessions at their door, never every launch or Desktop. */
    fun modNames(caller: String): List<String> {
        val mods = runner.surfaces().filter { it.project == null }.mapNotNull { offered(it, caller)?.name }
        return if (mods.isEmpty()) emptyList() else mods - theirs.names()
    }

    override fun server(name: String, head: String?, caller: String?): InProcessMcpServer? {
        jars.server(name, head, caller)?.let { return it }
        val surface = runner.surfaces().firstOrNull { it.name == name } ?: return null
        return offered(surface, caller)?.takeUnless { name in theirs.names() }
    }

    private fun offered(mod: ModSurface, caller: String?): ModMcpServer? {
        if (jars.reserves(mod.name)) return null
        val server = ModMcpServer(mod, sessions, caller == ModeCaller.DESKTOP.wire)
        return server.takeIf { it.offered }
    }
}
