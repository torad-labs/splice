package splice.mods.install

import splice.mods.ModProjects
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.UserPrincipal

/** A drop folder of packages that run as the operator: [root] holds them and [home] anchors every copy. */
public interface ModFolderPolicy {
    public val root: Path
    public val home: Path

    public fun available(): Boolean

    public fun safe(path: Path): Boolean
}

/** The global drop folder grants execution as the operator. Neither a different owner nor
 *  another writer may choose the package, replace any parent or supply executable content. */
public class GlobalModFiles(paths: StatePaths) : ModFolderPolicy {
    override val root: Path = paths.globalMods.toAbsolutePath().normalize()
    override val home: Path = root.parent.parent
    private val operator by lazy { ModOperator.of(home) }

    override fun available(): Boolean {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return false
        return listOf(home, root.parent, root).all(::safe)
    }

    override fun safe(path: Path): Boolean {
        if (Files.isSymbolicLink(path) || Files.getOwner(path, NOFOLLOW_LINKS) != operator) return false
        return Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).none { it == OTHERS_WRITE || it == GROUP_WRITE }
    }
}

/** A trusted project's `.splice/mods`, served while [projects] serves its folder. The operator owns every part, and
 *  no other user may write it. Group write is a checkout's common umask, as Claude Code accepts for `.mcp.json`. */
public class ProjectModFiles(override val home: Path, paths: StatePaths, private val projects: ModProjects) :
    ModFolderPolicy {
    override val root: Path = home.resolve(paths.modSource)
    private val operator by lazy { ModOperator.of(home) }

    override fun available(): Boolean {
        if (!projects.served(home) || !Files.isDirectory(root, NOFOLLOW_LINKS)) return false
        return listOf(home, root.parent, root).all(::safe)
    }

    override fun safe(path: Path): Boolean {
        if (Files.isSymbolicLink(path) || Files.getOwner(path, NOFOLLOW_LINKS) != operator) return false
        return OTHERS_WRITE !in Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)
    }
}

internal object ModOperator {
    public fun of(anchor: Path): UserPrincipal =
        anchor.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
}
