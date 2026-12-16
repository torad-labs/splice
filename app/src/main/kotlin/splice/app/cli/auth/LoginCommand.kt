package splice.app.cli.auth

import splice.app.auth.LoginAttempt
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.HandledFailures
import splice.topology.TopologyLoader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Resolves the CLI's arguments. Bare login opens Accounts; client providers use their native sign-in. */
internal class LoginCommand(
    // The flows' lines, which this verb prints to the terminal (LAYOUT-01: the flows no longer do).
    private val output: TerminalOutput = TerminalOutput { println(it) },
    private val openConsole: ConsoleAccountsOpen = DefaultConsoleAccountsOpen(output),
    private val claudeCli: ClaudeCliSignIn = ClaudeCliSignIn(output),
    private val input: Path = Path.of("/dev/fd/0"),
) {
    private val terminal = TerminalSignIn(output)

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
            AuthKindRegistry.from(provider.auth.kind) != AuthKind.Client ->
                terminal.login(LoginAttempt(key, provider, label))
            discard -> false.also {
                val remove = "remove an account on the console's Accounts page"
                output.line("splice: --discard has nothing to drop on '$key'; $remove")
            }
            inputClosed() -> false.also {
                output.line("splice: Input is closed. Use a terminal or run: splice login --no-browser")
            }
            else -> claudeCli.login(key, topology, label)
        }
    }

    /** A pipe may still deliver a paste-back code. Probe the null device without consuming or waiting for input. */
    private fun inputClosed(): Boolean = try {
        Files.isSameFile(input, Path.of("/dev/null"))
    } catch (failure: IOException) {
        HandledFailures.record("cli.login.input_probe", failure)
        false
    }

    /** The provider [arg] names, by its key, with that key. Null, with the line that says why, when it names none. */
    private fun resolveTarget(arg: String?, topology: Topology): Pair<String, ProviderConfig>? {
        if (arg == null) return soleSignIn(topology)
        val key = arg.takeIf { it in topology.providers }
            ?: claudeProvider(arg, topology)
            ?: headProvider(arg, topology)
        key?.let { return it to topology.providers.getValue(it) }
        output.line("splice: no provider '$arg' (providers: ${topology.providers.keys.sorted()})")
        return null
    }

    /** `claude`, the command a person types for Claude, names the one Claude provider when no provider has that key:
     *  `splice login claude` adds an account to it, the account the gateway runs Claude models on. */
    private fun claudeProvider(arg: String, topology: Topology): String? =
        topology.providers.filterValues { AuthKindRegistry.from(it.auth.kind) == AuthKind.Client }.keys.singleOrNull()
            ?.takeIf { arg == CLAUDE_COMMAND }

    /** A custom head's name or command, which no provider has: the provider the head sits on, which is what the person
     *  means, said in the words a head's launch uses (HeadsDeprecated), since a head that still launches must still
     *  sign in. It goes when custom heads do. */
    private fun headProvider(arg: String, topology: Topology): String? {
        val provider = topology.resolveHeadKeys(arg).mapNotNull { topology.heads[it]?.provider }.distinct()
            .singleOrNull()?.takeIf { it in topology.providers } ?: return null
        output.line(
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
            output.line("splice: no provider in splice.toml has a sign-in.")
        } else {
            output.line("splice: which provider? " + signIn.joinToString(", ") { "splice login $it" })
        }
        return null
    }

    /** Which providers support ANY sign-in flow (browser OAuth or api-key prompt) — keyed off auth.kind, matching
     *  login()'s own dispatch. The providers, not the heads (Nov 30, 2026): the gateway serves a provider with no
     *  head. */
    private fun signInProviders(topology: Topology): List<String> =
        topology.providers.filterValues { AuthKindRegistry.isOAuth(it.auth.kind) || it.auth.isApiKey }.keys.toList()
}
