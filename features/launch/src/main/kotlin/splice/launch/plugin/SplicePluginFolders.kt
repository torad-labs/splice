// The folders between a managed root and its files, checked before a write or a delete goes through them.
package splice.launch.plugin

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class SplicePluginFolders {
    /** Whether every folder from [root] down to [relPaths] is a real one or not there yet. A link in between leads a
     *  write or a delete to files Splice does not own. */
    public fun stayInside(root: Path, relPaths: List<String>): Boolean = relPaths
        .flatMap { rel -> generateSequence(Path.of(rel).parent) { it.parent } }
        .map(root::resolve)
        .all { dir ->
            !Files.exists(dir, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
        }
}
