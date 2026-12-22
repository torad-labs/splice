// NEW: V4-156 — `splice setup`'s post-install tail: which providers still need an OAuth sign-in, the
// per-provider sign-in prompts, and the closing next-steps block. Moved verbatim out of
// SetupCommand.kt, which reached concentration band HIGH.
//
// DECOMPOSED FOR THE RATIO, NOT FOR A DEFECT: SetupCommand.kt did not change at all in the range
// measured (own 0 percent, dC +0.0, --since 608f63b9); it crossed the line because its neighbours
// correctly got smaller. Nothing here was wrong where it was. The section moved rather than another
// because it is the one part of the wizard that runs AFTER the install and reads only the topology.
//
// IN A SUBPACKAGE, not beside SetupCommand: splice.app.cli is the repo's most crowded package and the
// concentration ratchet gates its file count, so a decomposition that dropped two more files into it
// would have moved the crowding rather than reduced it. splice.app.cli.prompt was already here, so
// the shape is the tree's own.
package splice.setup.wizard

import splice.accounts.status.CredentialPresence
import splice.core.head.ConfiguredHeadSelector
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepthProbe
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.gateway.GatewayReadiness
import splice.daemonclient.gateway.GatewayState
import splice.lifecycle.prices.PRICE_REFRESH_HOST
import splice.onboarding.LAUNCH_CLAUDE
import splice.setup.auth.CredentialFile
import splice.terminal.ConsoleConfirm

/** [loginHead] is SetupCommand's own sign-in seam, passed through so tests keep constructing one
 *  SetupCommand and the wizard keeps one login path. [env] is SetupCommand's threaded environment
 *  (the V4-177 rule beside that constructor): it decides both which heads hold a credential and
 *  how much colour the terminal gets, so neither answer can come from a different process env. */
internal class SetupSignIn(
    private val loginHead: HeadSignIn,
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val palette: CliPalette = CliPalette(ColorDepthProbe(env).depth()),
) {

    private val signIn = CredentialPresence(out)
    private val confirm = ConsoleConfirm()

    /** The providers splice.toml holds whose login splice has not got yet, in its order, by key: a plan is a provider
     *  (Nov 30, 2026, 0.7.0), so a file with no head offers every sign-in it needs. */
    private fun pendingSignIns(topology: Topology): List<PendingSignIn> =
        topology.providers.mapNotNull { (key, provider) ->
            PendingSignIn(key).takeIf {
                AuthKindRegistry.isOAuth(provider.auth.kind) && !authPresent(provider.auth.file, provider.auth.kind)
            }
        }

    internal suspend fun signInPending(topology: Topology): Boolean {
        val pending = pendingSignIns(topology)
        // No provider waits for a sign-in: nothing to say. Until Nov 11, 2026 this printed "wrapper installed." under
        // the spinner's own "Installed wrappers". The close below names every provider still missing a credential and
        // the command that fixes it.
        if (pending.isEmpty()) return true
        out.line(
            palette.paint(
                palette.quiet,
                "  Each subscription signs in separately for splice (its own credential file, any account).",
            ),
        )
        var ok = true
        for ((key) in pending) {
            if (confirm("Sign in to ${palette.paint(palette.signal, key)} now?", default = true)) {
                if (!loginHead(key)) ok = false
            } else {
                out.line("  " + palette.paint(palette.quiet, "skipped; sign in later with: splice login $key"))
            }
        }
        return ok
    }

    private fun authPresent(file: String?, kind: String): Boolean {
        val path = file ?: AuthKindRegistry.defaultAuthFileFor(kind) ?: return false
        return CredentialFile(out).present(path)
    }

    /** Promote a launch only for models actually published to the terminal. Files can suggest
     *  a missing sign-in but cannot prove the gateway has admitted one. */
    internal fun printNextSteps(
        topology: Topology,
        readiness: GatewayReadiness,
        launch: String = LAUNCH_CLAUDE,
    ) {
        val ready = topology.providers.filterKeys { it in readiness.terminal }
            .map { (key, provider) -> selector(key, provider) }
        val pending = topology.providers.filter { (key, provider) ->
            key !in readiness.terminal && provider.auth.kind != AuthKind.Client.wire &&
                !signIn.configured(key, provider, env)
        }.map { "splice login ${it.key}" }
        val next = nextAction(readiness.state, launch, pending.firstOrNull())
        out.line("")
        out.line("")
        out.line("      " + palette.strong + palette.signal + next + palette.off)
        out.line("")
        out.line("")
        if (ready.isNotEmpty()) {
            out.line("  " + palette.paint(palette.quiet, "in claude     ") + ready.joinToString("   "))
        }
        for (login in pending) {
            out.line("  " + palette.paint(palette.quiet, "needs login   ") + palette.paint(palette.signal, login))
        }
        out.line("")
        if (readiness.terminal.isNotEmpty()) {
            verbs(
                launch to "Claude Code on Splice (leaves default claude untouched)",
                "splice launch claude-desktop" to "a separate Claude Desktop on Splice (yours stays untouched)",
            )
        }
        verbs(
            "splice console" to "accounts, models and usage, in a browser",
            "splice status" to "see what's running",
            "splice doctor" to "anything wrong prints its fix",
            "splice setup --update" to "set up what a new release adds",
        )
        // Nov 12, 2026: the one request the daemon makes that nobody asked it for is said here, with its host and
        // the line that turns it off.
        out.line("")
        note("Once an hour splice fetches its price table from $PRICE_REFRESH_HOST:")
        note("one anonymous request. refresh_prices = false under [daemon] turns it off.")
        // Room before the frame's outro, which renders at column 0 and would otherwise read as one
        // more row of this list.
        out.line("")
    }

    /** What to type in `claude` for [provider]'s models: `/model <its selector>`, or its key where Claude Code picks
     *  among Claude's own models or none is declared. */
    private fun nextAction(state: GatewayState, launch: String, login: String?): String = when (state) {
        GatewayState.MODELS -> launch
        GatewayState.UNKNOWN, GatewayState.BLOCKED -> login ?: state.next
        GatewayState.EMPTY, GatewayState.REMOTE, GatewayState.DESKTOP_ONLY -> state.next
    }

    private fun selector(key: String, provider: ProviderConfig): String =
        ConfiguredHeadSelector.forProvider(key, provider)
            ?.takeUnless { provider.auth.kind == AuthKind.Client.wire }
            ?.let { "/model $it" }
            ?: key

    /** A sentence under the commands, in the quiet tone. */
    private fun note(text: String) {
        out.line("  " + palette.paint(palette.quiet, text))
    }

    /** Each command and what it is for, the commands padded to the longest one plus a gap, so the descriptions form a
     *  column. Until Nov 23, 2026 the width was a fixed 18, sized for "splice console", and every longer command
     *  ("splice launch claude-desktop" is 28) ran into its description. */
    private fun verbs(vararg rows: Pair<String, String>) {
        val width = rows.maxOf { it.first.length } + VERB_GAP
        for ((command, purpose) in rows) {
            out.line(
                "  " + palette.paint(palette.signal, command.padEnd(width)) + palette.paint(palette.quiet, purpose),
            )
        }
    }
}

/** The spaces between the longest command in the closing block and its description. */
private const val VERB_GAP = 3
