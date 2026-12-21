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

// why: matches ProjectTools FIRST_LOAD_MS so a cold Desktop /mcp/ call waits for the woken mod to settle.
private const val PROJECT_WAKE_MS = 10_000L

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

    /** Every mod served now, global or a served project's own (clean name or repo-slugged): the servers a launch or
     *  Desktop lists.
     *  For Desktop, remembered trusted projects keep their names across daemon restarts and idle expiry until their
     *  trust or `.splice/mods` is removed, or an active scan sees the mod itself removed. */
    fun modNames(caller: String): List<String> {
        val surfaces = runner.surfaces()
        val offered = surfaces.mapNotNull { surface -> offered(surface, caller)?.let { surface to it.name } }
        val live = offered.map { it.second }.toSet()
        val combined = if (caller == ModeCaller.DESKTOP.wire) {
            live + rememberedDesktopNames(offered, surfaces.map { it.name }.toSet())
        } else {
            live
        }
        return if (combined.isEmpty()) emptyList() else (combined - theirs.names()).sorted()
    }

    override suspend fun prepare(name: String, head: String?, caller: String?) {
        if (server(name, head, caller) != null) return
        val folders = runner.projectFolders ?: return
        val root = folders.projects.ownerOf(name) ?: return
        if (folders.projects.serve(root)) folders.ready(root, PROJECT_WAKE_MS)
    }

    override fun server(name: String, head: String?, caller: String?): InProcessMcpServer? {
        jars.server(name, head, caller)?.let { return it }
        val surface = runner.surfaces().firstOrNull { it.name == name } ?: return null
        return offered(surface, caller)?.takeUnless { name in theirs.names() }
    }

    private fun rememberedDesktopNames(offered: List<Pair<ModSurface, String>>, ready: Set<String>): Set<String> {
        val folders = runner.projectFolders ?: return emptySet()
        val projects = folders.projects
        val byRoot = offered.mapNotNull { (surface, name) -> surface.project?.root?.let { it to name } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }
        val scannedActive = projects.active().filter { folders.canRecord(it, ready) }.toSet()
        scannedActive.forEach { root -> projects.recordDesktopServers(root, byRoot[root].orEmpty()) }
        return projects.rememberedServers(excluding = scannedActive)
    }

    private fun offered(mod: ModSurface, caller: String?): ModMcpServer? {
        if (jars.reserves(mod.name)) return null
        val root = mod.project?.root
        if (root != null && runner.projectFolders?.projects?.served(root) != true) return null
        val server = ModMcpServer(mod, sessions, caller == ModeCaller.DESKTOP.wire)
        return server.takeIf { it.offered }
    }
}
