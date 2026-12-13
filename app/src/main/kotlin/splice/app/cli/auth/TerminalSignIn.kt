package splice.app.cli.auth

import splice.accounts.signin.LoginFailure
import splice.app.auth.LoginAttempt
import splice.app.auth.SignInChannel
import splice.app.auth.SignInResult
import splice.app.auth.SignInService
import splice.core.terminal.TerminalOutput
import splice.oauth.LoginObserver
import splice.upstream.codemode.ProcessDispatchers

/** Terminal interaction shared by explicit login and setup's confirmed sign-ins. */
internal class TerminalSignIn(
    override val output: TerminalOutput = TerminalOutput(::println),
) : SignInChannel {
    private val cli = CliSignIn()
    override val observer: LoginObserver? = null

    suspend fun login(attempt: LoginAttempt): Boolean {
        val result = run(attempt)
        if (result is SignInResult.Failed && !attempt.provider.auth.isCommand) {
            output.line("splice: login for '${attempt.headKey}' did not complete.")
        }
        cli.writeLoginOutcome(attempt.headKey, result)
        return result is SignInResult.SignedIn
    }

    suspend fun run(attempt: LoginAttempt): SignInResult {
        val result = SignInService(this).signIn(attempt)
        if (attempt.provider.auth.isCommand && result is SignInResult.Failed) {
            result.reason?.let { reason ->
                output.line("splice login ${attempt.headKey}: ${attempt.providerKey} is not signed in: $reason")
            }
        }
        return result
    }

    override fun apiKey(attempt: LoginAttempt): SignInResult =
        if (cli.apiKeyLogin(attempt.headKey, attempt.provider)) {
            SignInResult.SignedIn()
        } else {
            SignInResult.Failed(LoginFailure.NOT_COMPLETED)
        }

    override suspend fun command(attempt: LoginAttempt, login: String): SignInResult =
        CommandSignIn(attempt.headKey, attempt.providerKey, ProcessDispatchers().io(), output).inTerminal(login)
}
