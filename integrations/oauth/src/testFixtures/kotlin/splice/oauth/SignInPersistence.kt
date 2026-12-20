// NEW: a finished sign-in's persistence step, for consumers' tests (LAYOUT-01). The CLI's receipt
// tests in :app assert the label a login actually wrote; LoginIo is internal to this module, so they
// reach the real write path through this fixture rather than a widened production API.
package splice.oauth

import kotlinx.coroutines.runBlocking
import splice.core.terminal.TerminalOutput
import java.nio.file.Path

class SignInPersistence {
    /** Persists [authJson] for [account] exactly as a completed sign-in does, recording its label. */
    fun persist(path: Path, authJson: String, account: OAuthLoginAccount? = null): Boolean =
        runBlocking { LoginIo(TerminalOutput {}).persistIfSignedIn(path, authJson, account) }

    /** Persists an already parsed token response, as the login-end mint path does. */
    fun persist(path: Path, result: AuthJsonResult, account: OAuthLoginAccount? = null): Boolean =
        runBlocking { LoginIo(TerminalOutput {}).persistIfSignedIn(path, result, account) }

    /** Persists [authJson] and returns the lines printed for the operator. */
    fun persistWithOutput(
        path: Path,
        authJson: String,
        account: OAuthLoginAccount? = null,
    ): Pair<Boolean, String> {
        val out = StringBuilder()
        val ok =
            runBlocking { LoginIo(TerminalOutput { out.appendLine(it) }).persistIfSignedIn(path, authJson, account) }
        return ok to out.toString()
    }

    /** Releases a login account's reservation exactly as a finished or refused login does. */
    fun release(account: OAuthLoginAccount?) {
        account?.releaseReservation()
    }

    /** Runs the browser login flow's token exchange and persistence for [spec], printing to [output]. */
    fun exchangeAndPersist(spec: LoginSpec, code: String, output: TerminalOutput): Boolean =
        runBlocking { OAuthLoginFlow(output).exchangeAndPersist(spec, code) }
}
