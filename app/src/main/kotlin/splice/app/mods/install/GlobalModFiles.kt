package splice.app.mods.install

import splice.core.config.StatePaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE

/** The global drop folder grants execution as the operator. Neither a different owner nor
 *  another writer may choose the package, replace any parent or supply executable content. */
internal class GlobalModFiles(paths: StatePaths) {
    val root: Path = paths.globalMods.toAbsolutePath().normalize()
    val home: Path = root.parent.parent
    private val operator by lazy {
        home.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    }

    fun available(): Boolean {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return false
        return listOf(home, root.parent, root).all(::safe)
    }

    fun safe(path: Path): Boolean {
        if (Files.isSymbolicLink(path) || Files.getOwner(path, NOFOLLOW_LINKS) != operator) return false
        return Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).none { it == OTHERS_WRITE || it == GROUP_WRITE }
    }
}
