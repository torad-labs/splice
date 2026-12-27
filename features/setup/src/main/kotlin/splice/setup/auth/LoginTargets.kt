package splice.setup.auth

import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology

internal class LoginTargets(private val topology: Topology, private val output: TerminalOutput) {
    /** The sign-in's account key and the provider it signs in to. Never pick a provider by declaration order. */
    fun resolve(arg: String?): Pair<String, ProviderConfig>? {
        if (arg == null) return soleSignIn()
        val heads = topology.resolveHeadKeys(arg)
        if (heads.size > 1) return choose(heads)
        heads.singleOrNull()?.let { return headProvider(arg, it) }
        topology.providers[arg]?.let { return arg to it }
        return byCommand(arg)
    }

    private fun byCommand(arg: String): Pair<String, ProviderConfig>? {
        if (arg == CLAUDE_COMMAND) {
            val clients = topology.providers.filterValues { it.auth.kind == AuthKind.Client.wire }.keys
            if (clients.size > 1) return choose(clients)
            clients.singleOrNull()?.let { return it to topology.providers.getValue(it) }
        }
        output.line("splice: no provider '$arg' (providers: ${topology.providers.keys.sorted()})")
        return null
    }

    private fun choose(keys: Collection<String>): Pair<String, ProviderConfig>? {
        output.line("splice: which provider? " + keys.joinToString(", ") { "splice login $it" })
        return null
    }

    /** A custom head's name or command: the provider the head sits on, which is what the person
     *  means, said in the words a head's launch uses (HeadsDeprecated), since a head that still launches must still
     *  sign in. It goes when custom heads do. */
    private fun headProvider(arg: String, head: String): Pair<String, ProviderConfig> {
        val provider = topology.heads.getValue(head).provider
        val config = topology.providers.getValue(provider)
        // Unlike OAuth files, Claude folders and native account checks belong to this specific head.
        val target = if (config.auth.kind == AuthKind.Client.wire) head else provider
        output.line(
            "splice: `$arg` is a custom head, and custom heads are deprecated and will be removed in a coming " +
                "release: sign in with `splice login $provider`",
        )
        return target to config
    }

    /** No arg: the sole provider with a sign-in, else the choice — never whichever happens to be declared first. */
    private fun soleSignIn(): Pair<String, ProviderConfig>? {
        val signIn = signInProviders()
        signIn.singleOrNull()?.let { key -> return key to topology.providers.getValue(key) }
        if (signIn.isEmpty()) {
            output.line("splice: no provider in splice.toml has a sign-in.")
            return null
        }
        return choose(signIn)
    }

    /** Which providers support ANY sign-in flow (browser OAuth or api-key prompt) — keyed off auth.kind, matching
     *  login()'s own dispatch. The providers, not the heads (Nov 30, 2026): the gateway serves a provider with no
     *  head. */
    private fun signInProviders(): List<String> =
        topology.providers.filterValues {
            AuthKindRegistry.isOAuth(it.auth.kind) || it.auth.isApiKey || it.auth.kind == AuthKind.Client.wire
        }.keys.toList()
}
