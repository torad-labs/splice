// The parts of `splice setup` that need no I/O of their own: what was detected, and the summary the operator
// confirms. Split from SetupCommand, which runs the flow.
package splice.setup.wizard

import splice.core.topology.API_KEY_WIRE
import splice.core.topology.AuthKindRegistry
import splice.desktop.setup.DesktopMode
import splice.onboarding.AddProfiles
import splice.setup.capability.Capabilities
import splice.setup.capability.DesktopFacts
import splice.terminal.WizardFrame
import java.nio.file.Files
import java.nio.file.Path

internal class SetupMenu(private val frame: WizardFrame, private val profiles: AddProfiles) {
    /** What setup found on this machine before it asks anything, in the words the rest of the wizard uses. Until
     *  Nov 11, 2026 it printed the config's own identifiers ("Detected chatgpt-oauth, daemon"). */
    fun printDetected(facts: SetupFacts) {
        val bits = mutableListOf<String>()
        for (kind in AuthKindRegistry.knownKinds().filter { it.isOAuth }) {
            when (kind.wire) {
                in facts.spliceOwned -> bits.add("${kind.signInLabel} signed in")
                in facts.vendorCli -> bits.add("${kind.signInLabel} signed in to its own app")
            }
        }
        if (facts.claudeCodeLogin) bits.add("Claude Code signed in")
        if (facts.openRouterKey) bits.add("an OpenRouter key")
        if (facts.daemonUp) bits.add("splice running")
        facts.capabilities?.let { bits.addAll(tools(it)) }
        if (bits.isNotEmpty()) frame.step("Found here: ${bits.joinToString(", ")}")
    }

    /** The optional programs found, each in a few words: Claude Desktop with the mode splice has it in, agy and codex,
     *  and what Claude Code's managed settings say for the Code tab where there is something to name. */
    private fun tools(facts: Capabilities): List<String> = buildList {
        val desktop = facts.desktop
        if (desktop.program != null) add("Claude Desktop (${mode(desktop)})")
        if (facts.harness.agy != null) add("agy")
        if (facts.harness.codex != null) add("codex")
        desktop.managed?.detected()?.let(::add)
    }

    /** Claude Desktop's mode in the words the rest of the wizard uses. */
    private fun mode(desktop: DesktopFacts): String = when (desktop.mode) {
        DesktopMode.APP -> "default app on splice"
        DesktopMode.SIDE_BY_SIDE -> "Claude (Splice) gateway mode"
        DesktopMode.STANDARD -> "on splice's older Code-tab door"
        DesktopMode.OTHER -> "on another configuration"
        DesktopMode.OFF -> if (desktop.sideBySideApp) "Claude (Splice) launcher installed" else "not on splice"
    }

    fun summaryLines(path: Path, bin: Path, heads: List<String>, launchLines: List<String>): List<String> {
        // The summary lists what the install will do. The installer writes the file before setup runs, so until
        // Nov 11, 2026 every new install's summary opened on "No starter will be written because one is already
        // present": a line about nothing happening, in words ("starter") nobody had been given.
        val starter = "Starter topology (no plan) → $path".takeUnless { Files.exists(path) }
        val wrappers = "Wrapper commands under $bin"
        // Until Nov 11, 2026 a "Starting point" menu came before the list, and its pick did one thing: this summary
        // said "Connect the chosen plan with: splice add openrouter" for a plan the person had not ticked, on a
        // summary of what the install will do. The list is where a plan is chosen, so the menu and its line are gone.
        val adding = if (heads.isEmpty()) {
            emptyList()
        } else {
            // Said before the confirm: each plan is a provider of the gateway, reached from `claude` on splice.
            listOf(
                "Plans to connect: ${heads.joinToString(", ")}",
                "Their models run in Claude Code on splice: splice launch claude, then /model",
            )
        }
        val keys = if (heads.any { name -> profiles.find(name)?.provider?.authKind == API_KEY_WIRE }) {
            listOf("API keys written by splice add (keys.toml, 0600)")
        } else {
            emptyList()
        }
        return listOfNotNull(starter, wrappers) + adding + launchLines + keys
    }
}
