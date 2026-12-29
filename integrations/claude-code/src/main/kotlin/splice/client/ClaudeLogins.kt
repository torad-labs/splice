// NEW: V4-129 (FEATURES.md 4.5 "Claude logins"). Copies of Claude Code's OWN `.credentials.json` that an earlier splice
// stored under a label, each beside a record of its account. Claude Code's refresh tokens are single-use and rotate
// (claude-code #27933, #54443, #78020), so a stored copy goes stale at the first refresh of its account: on
// 2026-09-25 a launch put a five-day-old one back and upstream revoked the login (V4-237, V4-250). Nothing puts a
// stored copy back and nothing saves a new one. The copies only name Claude Code's own login on Accounts: a label
// belongs to it when the saved credential is the one it holds, and an access token is parsed for that match alone,
// never sent.
package splice.client

import splice.storage.config.StatePaths
import java.nio.file.Path

private const val LOGINS_DIR = "claude-logins"
internal const val CLAUDE_LOGIN_LABEL_PATTERN = "[A-Za-z0-9][A-Za-z0-9_-]{0,63}"
private val LABEL_SHAPE = Regex(CLAUDE_LOGIN_LABEL_PATTERN)

public class ClaudeLogins(
    storeDir: Path = StatePaths().stateDir.resolve(LOGINS_DIR),
) {
    private val store = LoginStore(storeDir)

    /** Every stored label, sorted, legacy copies included. An absent store dir reads as none. */
    public fun labels(): List<String> = store.labels()

    /** The label last selected, or null. */
    public fun selected(): String? = store.selected()

    /** A saved name belongs to this login only when its credential digest matches, never from a copied UUID. */
    public fun labelForCredential(key: String): String? {
        val matching = labels().filter { store.credentialKey(it) == key }
        return selected()?.takeIf(matching::contains) ?: matching.singleOrNull()
    }

    /** Relabel only a saved copy. The live file and the native place's stable id never move. */
    public fun relabel(old: String, label: String): ClaudeLoginResult = when {
        !LABEL_SHAPE.matches(label) -> ClaudeLoginResult.Refused("that is not a valid login label")
        old !in labels() -> ClaudeLoginResult.Refused("no stored Claude login named '$old'")
        label in labels() || store.taken(old, label) ->
            ClaudeLoginResult.Refused("a stored Claude login already uses '$label'")
        else -> {
            store.relabel(old, label)
            ClaudeLoginResult.Ok
        }
    }
}
