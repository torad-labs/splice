package splice.app.mods.install

import splice.app.mods.ModProjects
import java.nio.file.Path

/** A trusted project's folder package. Its process, store, log and `/mcp/` address are its own per project, so the
 *  same mod in two distinct repositories runs twice; only sessions of [root] hear its events, see its rows or get its
 *  tools. Linked git worktrees resolve to their main checkout, so one repository is one project. */
internal class ModProject(root: Path, private val projects: ModProjects) {
    val root: Path = projects.projectRoot(root)

    /** The daemon's name for the mod [name] of this folder: its manifest name when unambiguous, else a readable
     *  repository-slugged one. The mod itself still knows itself as [name]. */
    fun key(name: String): String = projects.key(root, name)

    fun admits(session: String?): Boolean = projects.root(session) == root
}
