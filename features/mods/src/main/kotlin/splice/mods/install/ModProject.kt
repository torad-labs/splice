package splice.mods.install

import splice.mods.ModProjects
import java.nio.file.Path

/** A trusted project's folder package. Its process, store, log and `/mcp/` address are its own per project, so the
 *  same mod in two distinct repositories runs twice; only sessions of [root] hear its events, see its rows or get its
 *  tools. Linked git worktrees resolve to their main checkout, so one repository is one project. */
public class ModProject(root: Path, private val projects: ModProjects) {
    public val root: Path = projects.projectRoot(root)

    /** The daemon's name for the mod [name] of this folder: its manifest name when unambiguous, else a readable
     *  repository-slugged one. The mod itself still knows itself as [name]. */
    public fun key(name: String): String = projects.key(root, name)

    internal fun served(): Boolean = projects.served(root)

    public fun admits(session: String?): Boolean = projects.root(session) == root
}
