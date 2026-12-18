package splice.app.mods.install

import splice.app.mods.ModProjects
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

// why: eight hex digits tell apart the checkouts one person serves at once (worktrees of one repository included).
private const val PROJECT_TAG = 8

/** A trusted project's folder package. Its process, store, log and `/mcp/` address are its own per folder, so the
 *  same mod in two checkouts runs twice; only sessions of [root] hear its events, see its rows or get its tools. */
internal class ModProject(val root: Path, private val projects: ModProjects) {
    private val tag = MessageDigest.getInstance("SHA-256").digest(root.toString().toByteArray())
        .let(HexFormat.of()::formatHex).take(PROJECT_TAG)

    /** The daemon's name for the mod [name] of this folder. The mod itself still knows itself as [name]. */
    fun key(name: String): String = "$name-$tag"

    fun admits(session: String?): Boolean = projects.root(session) == root
}
