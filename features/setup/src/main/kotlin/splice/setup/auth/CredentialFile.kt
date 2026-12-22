// A credential file's presence as setup reads it: denied access is not logged-out (DR-70), so setup never sends anyone
// to sign in again over a chmod.
package splice.setup.auth

import splice.core.terminal.TerminalOutput
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonFiles

/** [out] takes the line an unreadable file raises. */
internal class CredentialFile(private val out: TerminalOutput) {
    fun present(authFile: String): Boolean {
        val credential = DaemonFiles().credential(authFile) ?: return false
        credential.failure?.let {
            out.line(
                "splice: ${credential.path} unreadable (${SafeFailureText.render(it)}); " +
                    "treating the credential as present; fix access, not login",
            )
        }
        return true
    }
}
