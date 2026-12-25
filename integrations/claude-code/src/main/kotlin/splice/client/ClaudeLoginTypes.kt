// NEW: V4-276 — what a relabel of a stored login answers, and the head whose Claude Code login a place is. Split out of
// ClaudeLogins.kt for the concentration law; no behaviour of its own.
package splice.client

import java.nio.file.Path

public sealed class ClaudeLoginResult {
    public data object Ok : ClaudeLoginResult()

    public data class Refused(val reason: String) : ClaudeLoginResult()
}

/** A head as its Claude Code login sees it: its topology key, and its config dir. */
public data class ClaudeHead(val key: String, val configDir: Path)

/** Native default Claude keeps its account file outside its credential directory. */
public data class ClaudeLoginTarget(val head: ClaudeHead, val accountFile: Path)
