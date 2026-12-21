// PORT-OF: LoginIo.kt (writeLoginOutcome, outcomeText, apiKeyLogin, credentialConfigured,
// credentialFileConfigured, wrapperInstalled) @ eedb2539 — invariants unchanged: the terminal-and-
// install half of LoginIo, split off (LAYOUT-01) because the sign-in flows need none of it. Each
// member is the CLI's: the login receipt the /login hook reads, the masked api-key prompt, and the
// credential and wrapper presence that status, doctor, setup and add report. Credential presence
// itself is the accounts feature's CredentialPresence now; this delegates to it.
package splice.app.cli.auth

import splice.accounts.status.CredentialPresence
import splice.auth.SignInResult
import splice.client.login.LoginOutcomeFile
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.ProviderConfig
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.launch.wrap.WrappedClaudeLaunch
import splice.storage.config.InstallPaths
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import splice.topology.TopologyStatePaths
import java.nio.file.Files

/** The CLI's sign-in facts and prompts, held as a collaborator like LoginIo was (Kotlin style law,
 *  2026-08-15). */
internal class CliSignIn {

    private val presence = CredentialPresence(TerminalOutput(::println))

    /** THE RECEIPT (2026-08-01). /login runs detached, so stdout is lost; one line on disk is
     *  the only channel the head's /login hook can read back. Written for both outcomes. */
    internal fun writeLoginOutcome(headKey: String, result: SignInResult) {
        LoginOutcomeFile.write(TopologyStatePaths().current().stateDir, headKey, outcomeText(headKey, result))
    }

    /** A labeled account is discovered when the head is assembled (ManagedHeadFactory), so it is on
     *  disk now and in the pool after the next restart: the receipt says that, never "using". */
    internal fun outcomeText(headKey: String, result: SignInResult): String = when (result) {
        is SignInResult.SignedIn -> if (result.label == null) {
            "signed in; this session is using the new credentials."
        } else {
            "signed in as '${result.label}' and saved beside the primary. " +
                "It joins this head's pool after `splice restart`."
        }
        is SignInResult.Failed -> "sign-in did not complete. Run `$headKey login` in a terminal to see why."
    }

    // Masked read into ~/.config/splice/keys.toml — the key never hits shell history, ps, or a
    // transcript. Live daemons pick it up on the next request; restart only refreshes status.
    // DR-97: derives from the HEAD key — the same effectiveApiKeyEnv(ctx.key) every daemon arm
    // and doctor read; a provider-key derivation stored under a var nothing reads.
    internal fun apiKeyLogin(headKey: String, provider: ProviderConfig): Boolean {
        val envVar = provider.auth.effectiveApiKeyEnv(headKey)
        val console = System.console()
        val value = when {
            console == null -> {
                println("splice: no interactive console, so pipe it instead:")
                println("  printf '%s' \"\$KEY\" | splice key set $envVar --stdin")
                null
            }
            else -> console.readPassword("$headKey API key ($envVar): ")?.let { String(it).trim() }
        }
        if (value != null && value.isEmpty()) println("splice: empty key, nothing stored.")
        return !value.isNullOrEmpty() && Cancellables.runCatchingCancellable {
            val store = KeyStore(KeyStorePath.defaultPath())
            store.write(envVar, value)
            println("$envVar stored to ${store.path} (0600). Live daemons pick it up on the next request.")
        }.onFailure { System.err.println("splice: failed to store key: ${SafeFailureText.render(it)}") }.isSuccess
    }

    /** File / env / KeyStore presence for a head whose credential SPLICE holds — the accounts
     *  feature's fact, which doctor reads too; an unreadable file's line goes to stdout. */
    internal fun credentialConfigured(key: String, provider: ProviderConfig, envReader: EnvReader): Boolean =
        presence.configured(key, provider, envReader)

    internal fun wrapperInstalled(command: String, envReader: EnvReader): Boolean =
        Files.isSymbolicLink(InstallPaths(envReader = envReader).binDir.resolve(command))

    /** The command a person types for the head [key]: `claude` for the Claude head while his `claude` goes through
     *  splice, as the console names it (WrappedClaudeLaunch.typed), and the head's own [command] otherwise. */
    internal fun typedCommand(key: String, command: String, envReader: EnvReader): String =
        WrappedClaudeLaunch(WrappedHead(UserHome.dir(envReader), InstallPaths(envReader = envReader))).typed(key)
            ?: command
}
