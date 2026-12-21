package splice.app.cli.auth

import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

internal class LoginTargets(private val topology: Topology, private val output: TerminalOutput) {
    /** The provider [arg] names, by its key, with that key. Null, with the line that says why, when it names none. */
    fun resolve(arg: String?): Pair<String, ProviderConfig>? {
        if (arg == null) return soleSignIn()
        val key = headProvider(arg)
            ?: arg.takeIf { it in topology.providers }
            ?: claudeProvider(arg)
        key?.let { return it to topology.providers.getValue(it) }
        output.line("splice: no provider '$arg' (providers: ${topology.providers.keys.sorted()})")
        return null
    }

    /** `claude`, the command a person types for Claude, names the one Claude provider when no provider has that key:
     *  `splice login claude` adds an account to it, the account the gateway runs Claude models on. */
    private fun claudeProvider(arg: String): String? =
        topology.providers.filterValues { AuthKindRegistry.from(it.auth.kind) == AuthKind.Client }.keys.singleOrNull()
            ?.takeIf { arg == CLAUDE_COMMAND }

    /** A custom head's name or command: the provider the head sits on, which is what the person
     *  means, said in the words a head's launch uses (HeadsDeprecated), since a head that still launches must still
     *  sign in. It goes when custom heads do. */
    private fun headProvider(arg: String): String? {
        val provider = topology.resolveHeadKeys(arg).mapNotNull { topology.heads[it]?.provider }.distinct()
            .singleOrNull()?.takeIf { it in topology.providers } ?: return null
        output.line(
            "splice: `$arg` is a custom head, and custom heads are deprecated and will be removed in a coming " +
                "release: sign in with `splice login $provider`",
        )
        return provider
    }

    /** No arg: the sole provider with a sign-in, else the choice — never whichever happens to be declared first. */
    private fun soleSignIn(): Pair<String, ProviderConfig>? {
        val signIn = signInProviders()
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
    private fun signInProviders(): List<String> =
        topology.providers.filterValues { AuthKindRegistry.isOAuth(it.auth.kind) || it.auth.isApiKey }.keys.toList()
}
