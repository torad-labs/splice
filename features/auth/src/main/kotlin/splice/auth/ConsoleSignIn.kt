package splice.auth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import splice.accounts.signin.LoginFailure
import splice.core.auth.COMMAND_NOT_SIGNED_IN
import splice.core.auth.CommandCredentialState
import splice.core.auth.CommandCredentials
import splice.core.process.ProcessTree
import splice.core.terminal.TerminalOutput
import splice.oauth.LoginAnnouncement
import splice.oauth.LoginObserver
import splice.storage.process.ProcessRunner
import splice.upstream.codemode.ProcessDispatchers
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Resolve browser and device flows with the same provider specs as the terminal. */
public class ConsoleLoginFlow(private val specs: OAuthLoginSpecs) : LoginFlow {
    override suspend fun run(attempt: LoginAttempt, observer: LoginObserver): SignInResult {
        val channel = ConsoleSignIn(observer, ProcessDispatchers().io(), specs)
        return SignInService(channel).signIn(attempt)
    }
}

internal class ConsoleSignIn(
    override val observer: LoginObserver,
    private val io: CoroutineDispatcher,
    override val specs: OAuthLoginSpecs,
) : SignInChannel {
    override val output = TerminalOutput { }

    override fun apiKey(attempt: LoginAttempt): SignInResult =
        SignInResult.Failed(LoginFailure.NOT_COMPLETED)

    override suspend fun command(attempt: LoginAttempt, login: String): SignInResult {
        val exit = runInterruptible(io) { detached(login, observer) }
        if (exit != 0) {
            val reason = if (exit == LOGIN_TIMED_OUT) TIMED_OUT_WORDS else "login_command exited $exit"
            return SignInResult.Failed(LoginFailure.NOT_COMPLETED, reason)
        }
        val credential = attempt.provider.auth.credentialCommand
            ?: return SignInResult.Failed(LoginFailure.CONFIG, NO_CREDENTIAL_COMMAND)
        val credentials = CommandCredentials.of(attempt.providerKey, credential, CredentialCommands(io))
        return when (val state = credentials.renewNow()) {
            is CommandCredentialState.Held -> SignInResult.SignedIn()
            is CommandCredentialState.Failed -> SignInResult.Failed(
                LoginFailure.NOT_COMPLETED,
                if (state.said) "credential_command failed" else state.error,
            )
            CommandCredentialState.None -> SignInResult.Failed(LoginFailure.NOT_COMPLETED, COMMAND_NOT_SIGNED_IN)
        }
    }

    /** Both streams can carry the prompt. Neither is safe to replay as a failure reason. */
    private fun detached(login: String, observer: LoginObserver): Int {
        val process = ProcessRunner().pipe(
            listOf(COMMAND_SHELL, "-c", login),
            error = ProcessBuilder.Redirect.PIPE,
            input = ProcessBuilder.Redirect.from(File(NO_INPUT)),
        )
        val heard = Heard(observer)
        val out = CompletableFuture.runAsync { process.inputReader().forEachLine(heard::line) }
        val err = CompletableFuture.runAsync { process.errorReader().forEachLine(heard::line) }
        try {
            if (!process.waitFor(LOGIN_TIMEOUT_MIN, TimeUnit.MINUTES)) {
                ProcessTree(process).kill()
                return LOGIN_TIMED_OUT
            }
            CompletableFuture.allOf(out, err).get(READ_DRAIN_S, TimeUnit.SECONDS)
            return process.exitValue()
        } finally {
            // A cancelled sign-in (DELETE, or a newer one) stops its command too.
            if (process.isAlive) ProcessTree(process).kill()
        }
    }

    private class Heard(private val observer: LoginObserver) {
        private val announced = AtomicReference<String?>(null)

        fun line(line: String) {
            val url = ADDRESS.find(line)?.value ?: return
            if (announced.compareAndSet(null, url)) observer.announced(LoginAnnouncement(browserUrl = url))
        }
    }
}

private const val NO_CREDENTIAL_COMMAND = "its provider names no credential_command"
private const val TIMED_OUT_WORDS = "login_command timed out after 10 minutes"

/** The first http(s) address a line holds. */
private val ADDRESS = Regex("""https?://[^\s"'<>]+""")

// why: a browser or device sign-in a person has not finished in ten minutes was abandoned; the item decided the bound.
private const val LOGIN_TIMEOUT_MIN = 10L

// why: no command exits with it, so it tells a run that was ended at the bound from every exit the command chose.
private const val LOGIN_TIMED_OUT = -1

// why: once the command exits its pipes close; this only bounds a child that kept them open.
private const val READ_DRAIN_S = 5L
