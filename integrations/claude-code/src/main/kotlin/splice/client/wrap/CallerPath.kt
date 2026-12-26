// NEW: claude-door-link (Nov 29, 2026). The PATH of the shell a person types `claude` in, as their `splice claude door`
// sent it: the daemon's own PATH is a service manager's, not theirs. Two questions are asked of it. Which Claude Code
// the shell runs, so a `claude` installed somewhere other than the install's bin folder (npm, Homebrew, a version
// manager) can be linked there; and whether the shell would run the bin folder's `claude` once it is linked, since a
// link the shell never reaches puts nothing on the door. Before this a home with no `claude` in the bin folder was
// refused in a clause the command said after "claude is on the door now", with exit 0.
package splice.client.wrap

import splice.core.topology.CLAUDE_COMMAND
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path

/** A shell's PATH, [raw] as the shell holds it: folders joined by `:`. */
public class CallerPath(raw: String) {
    // A relative entry names a folder only from wherever the shell stands, so it is left out, as the bin folder never is.
    private val folders: List<Path> = raw.split(':').filter(String::isNotBlank).mapNotNull(PathProbe::spelled)
        .filter(Path::isAbsolute)

    /** The `claude` the shell runs: the first executable file named `claude` in a folder on PATH. */
    public fun claude(): Path? = claudes().firstOrNull()

    public fun claudes(): List<Path> = folders.map { it.resolve(CLAUDE_COMMAND) }.filter(::runnable)

    /** Why the shell would not run [cmd] once it is splice's: another `claude` in a folder PATH reads first, or
     *  [cmd]'s folder not on PATH at all, with what to change. Null when the shell runs [cmd]. */
    public fun passesOver(cmd: Path): String? {
        val folder = cmd.parent ?: return null
        val home = PathProbe.real(folder)
        val first = folders.firstOrNull { PathProbe.real(it) == home || runnable(it.resolve(CLAUDE_COMMAND)) }
        return when {
            first == null ->
                "$folder is not on your PATH, so your shell would not reach splice's `claude` at $cmd; add it to " +
                    "PATH in your shell's profile (export PATH=\"$folder:\$PATH\"), open a new shell, and run " +
                    "`splice claude door` again"
            PathProbe.real(first) == home -> null
            else ->
                "your shell runs ${first.resolve(CLAUDE_COMMAND)}, as PATH reads $first before $folder, so it would " +
                    "not reach splice's `claude` at $cmd; put $folder before $first on PATH in your shell's profile, " +
                    "open a new shell, and run `splice claude door` again"
        }
    }

    private fun runnable(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)
}
