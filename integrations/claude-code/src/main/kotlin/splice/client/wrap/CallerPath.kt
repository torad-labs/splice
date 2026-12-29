// NEW: claude-door-link (Nov 29, 2026). The PATH of the shell a person types `claude` in, as their `splice claude door`
// sent it: the daemon's own PATH is a service manager's, not theirs. Two questions are asked of it. Which Claude Code
// the shell runs, so a `claude` installed somewhere other than the install's bin folder (npm, Homebrew, a version
// manager) can be linked there; and whether the shell would run the bin folder's `claude` once it is linked.
// A shell that would not is still linked, and told the one line that changes it: Splice cannot set the PATH of a shell
// that is already running, and until Dec 29, 2026 it refused the whole move for that.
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

    /** What the shell runs in place of [cmd], which is splice's: another `claude` in a folder PATH reads first, or
     *  nothing of it because [cmd]'s folder is not on PATH, with the line that changes it. Null when it runs [cmd]. */
    public fun passesOver(cmd: Path): String? {
        val folder = cmd.parent ?: return null
        val home = PathProbe.real(folder)
        val first = folders.firstOrNull { PathProbe.real(it) == home || runnable(it.resolve(CLAUDE_COMMAND)) }
        val fix = "run `export PATH=\"$folder:\$PATH\"`, and put that line in your shell's profile to keep it"
        return when {
            first == null -> "but $folder is not on this shell's PATH, so it does not find that `claude`: $fix"
            PathProbe.real(first) == home -> null
            else ->
                "but `claude` in this shell is still ${first.resolve(CLAUDE_COMMAND)}, as PATH reads $first before " +
                    "$folder: $fix"
        }
    }

    private fun runnable(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)
}
