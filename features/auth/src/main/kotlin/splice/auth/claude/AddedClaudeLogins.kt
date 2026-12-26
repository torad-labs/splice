// NEW: door-default (docs/specs/door-default.md), the ruling of Nov 17, 2026, as amended for read-only reuse of the
// person's Claude Code login: Claude's models run on the Claude logins splice may use, the accounts added to splice and
// a native Claude Code login read from the person's own Claude folder without copying, writing or renewing it. Only the
// caller's own sign-in forwarded by a head is never a door login.
package splice.auth.claude

import splice.accounts.OWN_SIGN_IN_LABEL
import splice.head.HeldLogins

/** The logins a turn through the door may use: every pool login but the caller's own sign-in a head forwards
 *  ([OWN_SIGN_IN_LABEL]). Native places (`native:...`) are read-only logins splice may use; added accounts are its own. */
public class AddedClaudeLogins : HeldLogins {
    override fun held(label: String): Boolean = label != OWN_SIGN_IN_LABEL
}
