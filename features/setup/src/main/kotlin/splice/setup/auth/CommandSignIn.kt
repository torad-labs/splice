package splice.setup.auth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.accounts.signin.LoginFailure
import splice.auth.COMMAND_SHELL
import splice.auth.SignInResult
import splice.core.auth.COMMAND_NOT_SIGNED_IN
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import splice.daemonclient.LocalDaemon
import splice.storage.process.ProcessRunner
import java.time.Instant

/** A team's login_command owns the terminal; only the daemon runs the credential command. */
internal class CommandSignIn(
    private val head: String,
    private val provider: String,
    private val io: CoroutineDispatcher,
    private val output: TerminalOutput,
) {
    suspend fun inTerminal(login: String, env: EnvReader): SignInResult {
        val exit = withContext(io) {
            ProcessRunner().interactive(listOf(COMMAND_SHELL, "-c", login)).start().waitFor()
        }
        if (exit != 0) return SignInResult.Failed(LoginFailure.NOT_COMPLETED, "login_command exited $exit")
        return when (val read = renewedByDaemon(env)) {
            is Renewed.SignedIn -> {
                output.line(signedIn(read.expiresAt))
                SignInResult.SignedIn()
            }
            is Renewed.NotSignedIn -> SignInResult.Failed(LoginFailure.NOT_COMPLETED, read.why)
        }
    }

    private sealed class Renewed {
        data class SignedIn(val expiresAt: Instant?) : Renewed()

        data class NotSignedIn(val why: String) : Renewed()
    }

    /** The daemon runs the credential command now, then says whether it holds a key and until when. */
    private fun renewedByDaemon(env: EnvReader): Renewed {
        val local = LocalDaemon(env, output)
        val key = local.key()
            ?: return Renewed.NotSignedIn(NO_DAEMON)
        val base = local.url("/api/auth")
        val refreshed = ControlPlaneClient.send("$base/$head/refresh", "POST", key, RENEW_TIMEOUT_MS)
            ?: return Renewed.NotSignedIn(DAEMON_NO_ANSWER)
        if (refreshed.status != HttpStatus.OK) return refused(refreshed)
        return held(base, key, renewed = flag(JsonScalars.objectOrNull(Json, refreshed.body), "ok"))
    }

    private fun held(base: String, key: String, renewed: Boolean): Renewed {
        val state = ControlPlaneClient.send(base, "GET", key) ?: return Renewed.NotSignedIn(DAEMON_NO_ANSWER)
        return if (state.status == HttpStatus.OK) stateOf(state.body, renewed) else refused(state)
    }

    private fun refused(reply: ControlReply): Renewed {
        val error = JsonScalars.str(JsonScalars.objectOrNull(Json, reply.body), "error")
        return Renewed.NotSignedIn(error ?: "splice's daemon answered HTTP ${reply.status}")
    }

    private fun flag(answer: JsonObject?, name: String): Boolean =
        (answer?.get(name) as? JsonPrimitive)?.booleanOrNull == true

    /** What the daemon's /api/auth [body] says of this head: signed in until when, or why not. A key it still holds
     *  from before proves no sign-in: the command has to have given one now ([renewed]). */
    private fun stateOf(body: String, renewed: Boolean): Renewed {
        val auth = JsonScalars.objectOrNull(Json, body)?.get(head) as? JsonObject
            ?: return Renewed.NotSignedIn("splice's daemon does not know $head")
        if (renewed && flag(auth, "present")) {
            val expires = JsonScalars.str(auth, "expires_at")?.let { at ->
                Cancellables.runCatchingBestEffort { Instant.parse(at) }.fold(
                    onSuccess = { it },
                    onFailure = { failure ->
                        HandledFailures.record("cli.command_sign_in.parse_expires_at", failure)
                        null
                    },
                )
            }
            return Renewed.SignedIn(expires)
        }
        return Renewed.NotSignedIn(JsonScalars.str(auth, "error")?.takeIf(String::isNotBlank) ?: COMMAND_NOT_SIGNED_IN)
    }

    private fun signedIn(expiresAt: Instant?): String {
        val until = expiresAt?.let { " until ${LocalTimeText().at(it.epochSecond)}" }.orEmpty()
        return "Signed in to $provider$until"
    }
}

private const val NO_DAEMON = "splice's daemon is not running, so it holds no key; start it and run this again"
private const val DAEMON_NO_ANSWER = "splice's daemon did not answer"

// why: the credential command itself is bounded at 30 seconds (CredentialCommand); the reply waits a little longer.
private const val RENEW_TIMEOUT_MS = 40_000
