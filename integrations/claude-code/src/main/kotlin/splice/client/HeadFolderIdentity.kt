// NEW: Dec 29, 2026 — which folder a head's Claude folder really is. The launch that fills one and the retirement that
// empties one both leave the person's own ~/.claude alone, and both judged that on the path with its `..` steps
// dropped as text, so `<link>/../.claude` could be read as one folder and written as another.
package splice.client

import splice.storage.io.PathProbe
import java.nio.file.Path

internal class HeadFolderIdentity(home: Path) {
    private val global = home.resolve(Keys.VANILLA_DIR)

    /** Whether [folder] is the person's own ~/.claude, or would be once it is made: every link is followed before the
     *  `..` after it, as the disk does. */
    fun isGlobal(folder: Path): Boolean = PathProbe.throughLinks(folder) == PathProbe.throughLinks(global)
}
