// NEW: Dec 18, 2026 — one reading of Claude Code's folder trust for everything Splice runs from a project: the
// project's `.splice/` extensions and its `.splice/mcp-services` records, the same grant under which Claude Code itself
// runs the folder's `.mcp.json` servers and hooks unsandboxed as the user.
package splice.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.mcp.GIT_DIR
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path

private const val GRANT_PROJECTS = "projects"
private const val GRANT_ACCEPTED = "hasTrustDialogAccepted"

/** Claude Code trusts a folder when its `projects` record, or one of a parent up to the folder's git root, carries
 *  `hasTrustDialogAccepted: true` (bundle fn dS). Without a git root only the folder's own record counts. */
public class ClaudeFolderGrant {
    /** The folders [state], a `.claude.json` already read, carries that grant for, as it spells them: a copy, so a
     *  caller that keeps it does not keep [state]. */
    public fun accepted(state: JsonObject): Set<String> = (state[GRANT_PROJECTS] as? JsonObject).orEmpty()
        .filterValues { (it as? JsonObject)?.get(GRANT_ACCEPTED) == JsonPrimitive(true) }
        .keys.toSet()

    /** Whether the folders a `.claude.json` [accepted] trust [folder], an absolute real path. */
    public fun trusted(accepted: Set<String>, folder: Path): Boolean {
        val root = gitRoot(folder)
        val lineage = generateSequence(folder) { dir -> dir.parent?.takeIf { dir != root } }.toList()
        if (lineage.any { it.toString() in accepted }) return true
        // A record spelled through a link names the folder the link reaches: on macOS /tmp is /private/tmp, and a
        // session's real folder still finds the record written under the spelling the client was started in.
        val reached = accepted.mapNotNull { key ->
            PathProbe.spelled(key)?.takeIf { it.isAbsolute }?.let(PathProbe::resolved)
        }
        return lineage.any { it in reached }
    }

    /** The nearest folder at or above [folder] holding `.git`, else [folder]: the key of Claude Code's record. */
    public fun gitRoot(folder: Path): Path =
        generateSequence(folder) { it.parent }.firstOrNull { Files.exists(it.resolve(GIT_DIR)) } ?: folder
}
