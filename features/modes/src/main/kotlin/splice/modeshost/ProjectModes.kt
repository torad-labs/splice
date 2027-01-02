package splice.modeshost

import splice.core.util.LogSink
import splice.modes.api.FoundMode
import splice.modes.api.ModeCatalog
import splice.mods.ModProjects
import splice.mods.install.ModProject
import splice.mods.install.ProjectModFiles
import splice.storage.config.StatePaths
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Each served project's `.splice/mods` archives, loaded in the daemon as the operator's own folder is, and offered
 *  only to that project's sessions. A project whose trust or folder is gone, or that idled out, offers nothing. */
public class ProjectModes(
    private val paths: StatePaths,
    private val parent: ClassLoader,
    private val projects: ModProjects,
    private val log: LogSink,
    private val claims: RouteClaimsCheck,
) {
    private val empty = ModeCatalog(emptyList(), emptyList(), emptyList())
    private val folders = ConcurrentHashMap<Path, Folder>()

    /** The modes [root] serves now for one of its sessions, read again when its archives changed. */
    public fun catalog(root: Path): List<FoundMode> {
        projects.admitted(root)?.let { return read(it) }
        val target = projects.projectRoot(root)
        if (target != root && projects.served(target)) return emptyList()
        return drop(target)
    }

    private fun read(root: Path): List<FoundMode> {
        val folder = folders.computeIfAbsent(root) { Folder(ModProject(it, projects), modes(it)) }
        synchronized(folder) {
            folder.modes.refresh()
            folder.modes.report(log)
        }
        return folder.modes.catalog.modes
    }

    private fun drop(root: Path): List<FoundMode> {
        folders.remove(root)
        return emptyList()
    }

    /** The store name of [mode] when it is one of [root]'s, kept apart from a global mode and other projects. */
    public fun store(root: Path, mode: FoundMode): String = store(root, mode.name)

    /** [name] as one of [root]'s: a store, or a server's own address. */
    public fun store(root: Path, name: String): String =
        folders[projects.projectRoot(root)]?.project?.key(name) ?: name

    /** The archive of [root]'s `.splice/mods` that [mode] was loaded from, or null when it is not one of [root]'s. */
    public fun source(root: Path, mode: FoundMode): Path? = folders[root]?.modes?.source(mode)

    /** Every served project's modes, for routes no session names. */
    public fun served(): List<Pair<Path, FoundMode>> {
        val active = projects.active()
        folders.keys.retainAll(active)
        return active.flatMap { root -> read(root).map { root to it } }
    }

    private fun modes(root: Path): FolderModes =
        FolderModes(paths, parent, empty, claims, emptySet(), ProjectModFiles(root, paths, projects))

    private data class Folder(val project: ModProject, val modes: FolderModes)
}
