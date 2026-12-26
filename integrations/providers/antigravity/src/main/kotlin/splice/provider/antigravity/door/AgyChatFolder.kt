// The folder `agy` runs Claude Desktop's chats on, in splice's state folder: the person's own `~/.gemini`, linked entry
// by entry, without its `mcp_config.json`. A chat hands over every tool Desktop gives it (DoorToolBridge), the person's
// MCP servers among them, and agy would start its own copy of each beside them: it reads that file in every session, no
// option turns it off, and it keeps both of a name. The sign-in, settings, history, rules, skills and plugins are the
// person's, as they were.
package splice.provider.antigravity.door

import splice.core.topology.profile.GEMINI_FOLDER
import splice.provider.antigravity.AGY_CONFIG_FOLDER
import splice.provider.antigravity.AGY_MCP_FILE
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

public class AgyChatFolder(private val folder: Path, home: Path) {
    private val theirs = home.resolve(GEMINI_FOLDER)

    /** The folder, with a link to each entry of the person's that it lacks. */
    public fun lay(): Path {
        link(theirs, folder, except = AGY_CONFIG_FOLDER)
        link(theirs.resolve(AGY_CONFIG_FOLDER), folder.resolve(AGY_CONFIG_FOLDER), except = AGY_MCP_FILE)
        return folder
    }

    private fun link(from: Path, to: Path, except: String) {
        Files.createDirectories(to)
        if (!Files.isDirectory(from)) return
        val entries = Files.list(from).use { it.toList() }
        entries.filter { it.fileName.toString() != except }.forEach { entry ->
            val link = to.resolve(entry.fileName)
            if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(link, entry)
        }
    }
}
