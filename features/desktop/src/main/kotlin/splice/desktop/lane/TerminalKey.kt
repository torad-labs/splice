// NEW: the terminal's door key as one definition (Nov 30, 2026), shared by the daemon, which matches the bearer the
// terminal's `claude` presents, and by `splice add`'s live turn, which presents it as `claude` would. Whichever reads
// the file first mints it, as Claude Desktop's key is minted by the daemon or `splice desktop`.
package splice.desktop.lane

import splice.core.util.LogSink
import splice.storage.config.FileHeldKey
import splice.storage.config.StatePaths

/** The key in [StatePaths.terminalKeyFile]; [log] takes the line a loud re-mint says. */
public class TerminalKey(statePaths: StatePaths, log: LogSink) {
    public val held: FileHeldKey = FileHeldKey(
        file = statePaths.terminalKeyFile,
        prefix = TERMINAL_KEY_PREFIX,
        tag = "claude",
        consequence = "a `claude` session started before is refused at the door; a new one carries the new key",
        log = log,
    )
}

// What the terminal's key starts with, so it is told from Desktop's at a glance.
private const val TERMINAL_KEY_PREFIX = "splice-terminal-"
