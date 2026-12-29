// Everything under a folder as it is, so a test can say that nothing in it changed.
package splice.client.profile

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

internal class FolderSnapshot(private val root: Path) {
    /** Every path under the folder (links as links), with a file's bytes and time and a link's target. */
    fun taken(): Map<String, String> = Files.walk(root).use { paths ->
        paths.toList().associate { path ->
            val what = when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isRegularFile(path) -> "file:" + path.readText() + Files.getLastModifiedTime(path)
                else -> "dir"
            }
            root.relativize(path).toString() to what
        }
    }
}
