// NEW: terminal launch profiles (issue #791, comment §4). A folder inside a profile taken away whole before it is
// rebuilt: each link is removed as a link and never followed, so nothing it points at (the person's plugins in
// `~/.claude`) is ever reached; and the folder is counted before anything in it goes, so one that is not what it seems
// stops the launch with a reason and is left whole.
package splice.client.profile

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class ProfileTree(private val maxEntries: Int = PROFILE_MAX_ENTRIES) {
    /** [dir] and everything under it removed; nothing when it is not there. A link at [dir] is removed as a link. */
    fun clear(dir: Path) {
        if (Files.isSymbolicLink(dir) || Files.isRegularFile(dir)) return Files.delete(dir)
        if (!Files.isDirectory(dir)) return
        // A folder is listed before what is in it, so the reverse empties each one before it goes.
        val found = Files.walk(dir).use { paths -> paths.limit(maxEntries + 2L).toList() }
        if (found.size - 1 > maxEntries) throw IOException("$dir holds more than $maxEntries entries; not cleared")
        found.asReversed().forEach(Files::delete)
    }
}

// why: a profile's folder holds tens of skills, agents, commands or plugin links; 4096 is far above that, so a folder
// that is not what it seems can't hold a launch up.
private const val PROFILE_MAX_ENTRIES: Int = 4096
