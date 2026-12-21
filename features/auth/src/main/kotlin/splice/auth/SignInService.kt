package splice.auth

import splice.accounts.signin.LoginFailure
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderConfig
import splice.core.util.SafeFailureText
import splice.oauth.DeviceLoginFlow
import splice.oauth.DeviceLoginSpec
import splice.oauth.LoginObserver
import splice.oauth.LoginSpec
import splice.oauth.OAuthAccountRefused
import splice.oauth.OAuthLoginAccount
import splice.oauth.OAuthLoginFlow
import splice.oauth.OAuthLoginRefusal
import splice.oauth.PasteSource
import splice.topology.TopologyLoader
import java.io.InputStream
import java.nio.file.Path

/** Provider-specific login spec supplied by the host so :features-auth stays free of provider modules. */
public sealed class OAuthLoginChoice {
    public data class Browser(public val spec: LoginSpec) : OAuthLoginChoice()
    public data class Device(public val spec: DeviceLoginSpec) : OAuthLoginChoice()
}

public fun interface OAuthLoginSpecs {
    public fun spec(
        kind: AuthKind.OAuth,
        head: String,
        file: Path,
        label: String?,
        output: TerminalOutput,
    ): OAuthLoginChoice
}

/** A console route may name a different head. Credentials belong to the resolved provider, not the route. */
public data class LoginAttempt(
    public val providerKey: String,
    public val provider: ProviderConfig,
    public val label: String? = null,
    public val headKey: String = providerKey,
) {
    override fun toString(): String = "LoginAttempt(<redacted>)"
}

public sealed class SignInResult {
    /** The label actually written, never the requested "auto". */
    public data class SignedIn(public val label: String? = null) : SignInResult()

    public data class Failed(public val kind: LoginFailure, public val reason: String? = null) : SignInResult()
}

/** Only an attached terminal may prompt for keys or let OAuth open a browser. */
public interface SignInChannel {
    public val output: TerminalOutput
    public val observer: LoginObserver?
    public val specs: OAuthLoginSpecs
        get() = error("host must supply OAuthLoginSpecs")

    public fun apiKey(attempt: LoginAttempt): SignInResult
    public suspend fun command(attempt: LoginAttempt, login: String): SignInResult
}

/** One dispatch for explicit provider sign-ins. Native client logins belong to the client. */
public class SignInService(private val channel: SignInChannel) {
    public suspend fun signIn(attempt: LoginAttempt): SignInResult = try {
        val auth = attempt.provider.auth
        when (val kind = AuthKindRegistry.from(auth.kind)) {
            is AuthKind.OAuth -> oauth(attempt, kind)
            AuthKind.Client -> unsupported(attempt)
            null -> unregistered(attempt)
        }
    } catch (e: OAuthAccountRefused) {
        refused(LoginFailure.CONFIG, e.reason)
    } catch (e: IllegalArgumentException) {
        refused(LoginFailure.CONFIG, SafeFailureText.render(e))
    }

    private suspend fun unregistered(attempt: LoginAttempt): SignInResult {
        val auth = attempt.provider.auth
        return when {
            auth.isCommand -> command(attempt)
            !auth.isApiKey -> unsupported(attempt)
            attempt.label != null -> refused(
                LoginFailure.NOT_COMPLETED,
                "--label is only supported for OAuth providers",
            )
            else -> channel.apiKey(attempt)
        }
    }

    // Once an OAuth flow starts it already reports persistence errors to this output.
    private fun refused(kind: LoginFailure, reason: String): SignInResult {
        channel.output.line("splice: $reason")
        return SignInResult.Failed(kind, reason)
    }

    private suspend fun command(attempt: LoginAttempt): SignInResult {
        val login = attempt.provider.auth.loginCommand?.takeIf(String::isNotBlank)
            ?: return SignInResult.Failed(
                LoginFailure.CONFIG,
                "its provider names no login_command, so splice cannot sign you in; sign in with your team's own tool",
            )
        return channel.command(attempt, login)
    }

    private fun unsupported(attempt: LoginAttempt) = refused(
        LoginFailure.NOT_COMPLETED,
        "provider '${attempt.headKey}' uses ${attempt.provider.auth.kind} auth, " +
            "so there is no browser login for that kind.",
    )

    private suspend fun oauth(attempt: LoginAttempt, kind: AuthKind.OAuth): SignInResult {
        val file = LoginFiles.oauthAuthPath(attempt.provider)
        val choice = channel.specs.spec(kind, attempt.headKey, file, attempt.label, channel.output)
        return when (choice) {
            is OAuthLoginChoice.Browser -> browser(choice.spec)
            is OAuthLoginChoice.Device -> device(choice.spec)
        }
    }

    private val noPaste = object : PasteSource {
        override fun interactive(): Boolean = false

        override fun input(): InputStream = InputStream.nullInputStream()
    }

    private suspend fun browser(spec: LoginSpec): SignInResult {
        val flow = if (channel.observer != null) {
            OAuthLoginFlow(channel.output, paste = noPaste)
        } else {
            OAuthLoginFlow(channel.output)
        }
        return outcome(flow.run(spec, channel.observer), spec.account)
    }

    private suspend fun device(spec: DeviceLoginSpec): SignInResult =
        outcome(DeviceLoginFlow(channel.output).run(spec, observer = channel.observer), spec.account)

    private fun outcome(ok: Boolean, account: OAuthLoginAccount?): SignInResult {
        if (ok) return SignInResult.SignedIn(account?.persistedLabel())
        val reason = account?.refusal()
        val failure = when (account?.refusalKind()) {
            OAuthLoginRefusal.DISK -> LoginFailure.FILE
            OAuthLoginRefusal.ALREADY_THERE -> LoginFailure.ALREADY_ADDED
            OAuthLoginRefusal.ACCOUNT -> LoginFailure.CONFIG
            OAuthLoginRefusal.NETWORK -> LoginFailure.NETWORK
            OAuthLoginRefusal.NOT_COMPLETED, null -> LoginFailure.NOT_COMPLETED
        }
        return SignInResult.Failed(failure, reason)
    }
}

/** Sign-in and account edits use the same explicit or registry-owned file, never a native app's by default. */
internal object LoginFiles {
    public fun oauthAuthPath(provider: ProviderConfig): Path {
        val file = requireNotNull(provider.auth.loginFile) {
            "no default credential file for auth kind '${provider.auth.kind}'"
        }
        return Path.of(TopologyLoader.expandHome(file))
    }
}
