// NEW: `splice login <provider>` — resolves the provider by its key and runs the right sign-in (codex = ChatGPT, grok =
// xAI SuperGrok). Nov 30, 2026 (0.7.0): the word is a provider's key; a head's name is not one, so it is an unknown
// provider. The OAuth flows write the file the provider reads (~/.codex/auth.json, ~/.grok/auth.json), so the gateway
// serves it once signed in. Vendor spec builders
// live in LoginCodex/LoginGrok/LoginKimi/LoginMuse (concentration HIGH, 2026-08-19). :app is wall-exempt for println.
package splice.app.cli.auth

import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.terminal.TerminalOutput
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.SafeFailureText
import splice.oauth.DeviceLoginFlow
import splice.oauth.LoginObserver
import splice.oauth.LoginSpec
import splice.oauth.OAuthAccountRefused
import splice.oauth.OAuthLoginAccount
import splice.oauth.OAuthLoginFlow
import splice.oauth.codex.LoginCodex
import splice.oauth.grok.LoginGrok
import splice.oauth.kimi.LoginKimi
import splice.oauth.muse.LoginMuse
import splice.topology.TopologyLoader
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path
import java.nio.file.Paths

/** The `login` verb as a cohesive unit of behavior (Kotlin style law, 2026-08-15: main sources
 *  carry no top-level functions). Every member keeps the old function's name, so the diff at each
 *  call site is a receiver insertion. */
internal class LoginCommand(
    // The flows' lines, which this verb prints to the terminal (LAYOUT-01: the flows no longer do).
    private val output: TerminalOutput = TerminalOutput { println(it) },
    private val openConsole: ConsoleAccountsOpen = DefaultConsoleAccountsOpen(output),
    private val claudeCli: ClaudeCliSignIn = ClaudeCliSignIn(output),
) {

    private val codex = LoginCodex()
    private val grok = LoginGrok()
    private val kimi = LoginKimi()
    private val muse = LoginMuse(output)
    private val cliSignIn = CliSignIn()

    internal suspend fun login(
        arg: String?,
        label: String? = null,
        discard: Boolean = false,
        openBrowser: Boolean = true,
    ): Boolean {
        // Bare `splice login` opens Splice Console's Accounts page, the single place logins are managed.
        val bare = arg == null && label == null && !discard
        return if (bare) openConsole(openBrowser) else loginTarget(arg, label, discard)
    }

    private suspend fun loginTarget(arg: String?, label: String?, discard: Boolean): Boolean {
        val topology = TopologyLoader.loadOrMaterialize(TopologyLoader.configPath())
        val (key, provider) = resolveTarget(arg, topology) ?: return false
        // V4-276 + signin-e2e: a Claude provider adds an account through Claude Code's own sign-in, named [label] when
        // one is given. --discard dropped the unsaved login of a head's own Claude Code config dir, which a provider
        // does not have: an added account is removed on the console's Accounts page.
        return when {
            provider.auth.kind != CLIENT_AUTH_KIND -> signIn(key, provider, topology, label)
            discard -> false.also {
                val remove = "remove an account on the console's Accounts page"
                println("splice: --discard has nothing to drop on '$key'; $remove")
            }
            else -> claudeCli.login(key, topology, label)
        }
    }

    private suspend fun signIn(headKey: String, provider: ProviderConfig, topology: Topology, label: String?): Boolean {
        val result = runLoginAttempt(headKey, provider, topology, label)
        if (!result.ok && !provider.auth.isCommand) println("splice: login for '$headKey' did not complete.")
        cliSignIn.writeLoginOutcome(headKey, result.ok, result.account)
        return result.ok
    }

    // kimi uses the RFC 8628 device flow (no loopback); codex/grok use the browser-loopback flow;
    // api-key heads get a masked terminal prompt into the KeyStore (no browser anywhere).
    // Internal for the DR-97 arm (the head-key derivation is a call-site contract).
    internal suspend fun runLoginFlow(
        headKey: String,
        provider: ProviderConfig,
        topology: Topology,
        label: String? = null,
    ): Boolean = runLoginAttempt(headKey, provider, topology, label).ok

    /** V4-132: the console's login-id/poll seam (LoginSessions) reuses THIS dispatch rather than
     *  re-deriving auth-kind -> flow routing a second time — [runLoginAttempt] is already the
     *  single source [login] and [runLoginFlow] share. Widened to `internal` (from `private`) and
     *  given an [observer] for exactly that call; every existing call site passes null and is
     *  unaffected. api-key heads have no off-request answer (the flow needs an interactive
     *  console), so an observed api-key login degrades to [LoginResult] false through the same
     *  `System.console() == null` branch [CliSignIn.apiKeyLogin] already takes headless —
     *  never a crash, never a second dispatch table. */
    internal suspend fun runLoginAttempt(
        headKey: String,
        provider: ProviderConfig,
        topology: Topology,
        label: String?,
        observer: LoginObserver? = null,
    ): LoginResult = try {
        when (provider.auth.kind) {
            "kimi-oauth" -> {
                val spec = kimi.spec(headKey, oauthAuthPath(provider), label)
                val ok = DeviceLoginFlow(output).run(spec, observer = observer)
                LoginResult(ok, spec.account, spec.account?.refusal())
            }
            "muse-oauth" -> {
                val spec = muse.spec(headKey, oauthAuthPath(provider), label)
                val ok = DeviceLoginFlow(output).run(spec, observer = observer)
                LoginResult(ok, spec.account, spec.account?.refusal())
            }
            // DR-97: the HEAD key, not the provider key — the daemon reads
            // effectiveApiKeyEnv(ctx.key), so the prompt must store under that var.
            "api-key" -> if (label == null) {
                LoginResult(cliSignIn.apiKeyLogin(headKey, provider))
            } else {
                println("splice: --label is only supported for OAuth providers")
                LoginResult(false)
            }
            else -> otherLogin(headKey, provider, topology, label, observer)
        }
    } catch (e: OAuthAccountRefused) {
        println("splice: ${e.reason}")
        LoginResult(false, refusal = e.reason)
    } catch (e: IllegalArgumentException) {
        val reason = SafeFailureText.render(e)
        println("splice: $reason")
        LoginResult(false, refusal = reason)
    }

    // custom-provider (cp-login): a provider on command auth signs in by the team's own sign-in, in the terminal here
    // or in the daemon for the console; any other kind by its browser sign-in.
    private suspend fun otherLogin(
        headKey: String,
        provider: ProviderConfig,
        topology: Topology,
        label: String?,
        observer: LoginObserver?,
    ): LoginResult {
        if (!provider.auth.isCommand) return browserLogin(headKey, provider, label, observer)
        val providerKey = topology.heads[headKey]?.provider ?: headKey
        val sign = CommandSignIn(headKey, providerKey, provider, ProcessDispatchers().io(), output)
        return if (observer == null) sign.inTerminal() else sign.inDaemon(observer)
    }

    private suspend fun browserLogin(
        headKey: String,
        provider: ProviderConfig,
        label: String?,
        observer: LoginObserver?,
    ): LoginResult {
        val spec = specFor(headKey, provider, label) ?: return LoginResult(false)
        val ok = OAuthLoginFlow(output).run(spec, observer)
        return LoginResult(ok, spec.account, spec.account?.refusal())
    }

    // internal (V4-132): LoginSessions (splice.app) reads .ok/.account off runLoginAttempt's result.
    internal data class LoginResult(
        val ok: Boolean,
        val account: OAuthLoginAccount? = null,
        val refusal: String? = null,
        // custom-provider (cp-accounts): the refusal is a sign-in that did not finish (a login_command that exited,
        // ran out of time or left no key), which a press of Try again can mend, never the config's
        val unfinished: Boolean = false,
    )

    /** The provider [arg] names, by its key, with that key. Null, with the line that says why, when it names none. */
    private fun resolveTarget(arg: String?, topology: Topology): Pair<String, ProviderConfig>? {
        if (arg == null) return soleSignIn(topology)
        val key = arg.takeIf { it in topology.providers }
            ?: claudeProvider(arg, topology)
            ?: headProvider(arg, topology)
        key?.let { return it to topology.providers.getValue(it) }
        println("splice: no provider '$arg' (providers: ${topology.providers.keys.sorted()})")
        return null
    }

    /** `claude`, the command a person types for Claude, names the one Claude provider when no provider has that key:
     *  `splice login claude` adds an account to it, the account the gateway runs Claude models on. */
    private fun claudeProvider(arg: String, topology: Topology): String? =
        topology.providers.filterValues { it.auth.kind == CLIENT_AUTH_KIND }.keys.singleOrNull()
            ?.takeIf { arg == CLAUDE_COMMAND }

    /** A custom head's name or command, which no provider has: the provider the head sits on, which is what the person
     *  means, said in the words a head's launch uses (HeadsDeprecated), since a head that still launches must still
     *  sign in. It goes when custom heads do. */
    private fun headProvider(arg: String, topology: Topology): String? {
        val provider = topology.resolveHeadKeys(arg).mapNotNull { topology.heads[it]?.provider }.distinct()
            .singleOrNull()?.takeIf { it in topology.providers } ?: return null
        println(
            "splice: `$arg` is a custom head, and custom heads are deprecated and will be removed in a coming " +
                "release: sign in with `splice login $provider`",
        )
        return provider
    }

    /** No arg: the sole provider with a sign-in, else the choice — never whichever happens to be declared first. */
    private fun soleSignIn(topology: Topology): Pair<String, ProviderConfig>? {
        val signIn = signInProviders(topology)
        signIn.singleOrNull()?.let { key -> return key to topology.providers.getValue(key) }
        if (signIn.isEmpty()) {
            println("splice: no provider in splice.toml has a sign-in.")
        } else {
            println("splice: which provider? " + signIn.joinToString(", ") { "splice login $it" })
        }
        return null
    }

    private fun specFor(headKey: String, provider: ProviderConfig, label: String?): LoginSpec? =
        when (provider.auth.kind) {
            "chatgpt-oauth" -> codex.spec(headKey, oauthAuthPath(provider), label)
            "grok-oauth" -> grok.spec(headKey, oauthAuthPath(provider), label)
            else -> {
                println("splice: '$headKey' uses ${provider.auth.kind} auth, which has no browser login.")
                null
            }
        }

    /** The file a login writes: [splice.core.topology.AuthConfig.loginFile], the one resolver the daemon, status and
     *  login share (audit, Nov 9, 2026), so all three name the same file: the provider's explicit auth.file, else the
     *  registry's splice-owned default for its kind (AuthKind header, 2026-09-05). The native apps' files are never a
     *  fallback here — an operator opts into one by naming it. Only reached for registered OAuth
     *  kinds, whose default is non-null by construction. */
    internal fun oauthAuthPath(provider: ProviderConfig): Path {
        val file = requireNotNull(provider.auth.loginFile) {
            "no default credential file for auth kind '${provider.auth.kind}'"
        }
        return Paths.get(TopologyLoader.expandHome(file))
    }

    /** Which providers support ANY sign-in flow (browser OAuth or api-key prompt) — keyed off auth.kind, matching
     *  login()'s own dispatch. The providers, not the heads (Nov 30, 2026): the gateway serves a provider with no
     *  head. */
    private fun signInProviders(topology: Topology): List<String> =
        topology.providers.filterValues { it.auth.kind.endsWith("oauth") || it.auth.kind == "api-key" }.keys.toList()
}
