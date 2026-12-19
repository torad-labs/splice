// NEW: v0.4.0 spec section 1 — the two questions `splice add` asks that setup's `add --yes` skipped: which of a
// profile's models to write, with their context windows, and one optional short live turn once the provider is up.
// Off a terminal nothing is asked: every plan keeps its profile's models and no live turn runs, as before.
package splice.app.cli.setup

import splice.app.AddWiring
import splice.app.ConsolePrompter
import splice.configuration.add.AddLiveTurn
import splice.configuration.add.AddModelChoice
import splice.configuration.add.AddProfile
import splice.configuration.add.AddProfiles
import splice.configuration.add.WINDOW_ATTEMPTS
import splice.core.head.ConfiguredHeadSelector
import splice.core.topology.AuthKind
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.terminal.MultiSelectOutcome
import splice.terminal.SelectOption

/** What the person chose for one plan: the `splice add` arguments that write it, and whether to check it live. */
internal data class HeadChoice(val addArgs: List<String>, val live: Boolean, val summary: String)

internal class SetupHeadChoices(
    private val prompts: SetupPrompts,
    private val profiles: AddProfiles,
    private val line: ConsolePrompter = ConsolePrompter(),
    private val liveTurn: AddLiveTurn = AddWiring.liveTurn(),
) {
    // The last answers, kept for [checkLive] after the install.
    private var answers: Map<String, HeadChoice> = emptyMap()

    /** Asks, for each ticked plan, its models and windows and whether to run the live turn. Empty off a terminal. */
    fun ask(heads: List<String>): Map<String, HeadChoice> {
        if (!prompts.hasConsole()) return emptyMap<String, HeadChoice>().also { answers = it }
        return heads.associateWith { name ->
            val profile = profiles.find(name)
            val offered = profile?.modelChoices.orEmpty()
            val picked = if (offered.isEmpty()) emptyList() else models(name, offered)
            val live = liveTurn(name, profile)
            val args = picked.flatMap { listOf("--model", "${it.id}:${it.contextWindow}") }
            val said = summary(name, profile, picked, live)
            HeadChoice(args, live, said)
        }.also { answers = it }
    }

    /** A provider that forwards the caller's Claude login has no configured selector to check a live turn on. */
    private fun liveTurn(name: String, profile: AddProfile?): Boolean {
        if (profile?.provider?.authKind == AuthKind.Client.wire) return false
        return prompts.frame.confirm("Run one short live turn against '$name' once it is up?", false)
    }

    private fun summary(name: String, profile: AddProfile?, picked: List<AddModelChoice>, live: Boolean): String {
        val said = when {
            picked.isNotEmpty() -> picked.joinToString(", ") { it.id }
            profile?.ownModels == true -> "Claude Code's own models"
            else -> "discovered automatically from its API"
        }
        return "$name: $said${if (live) ", then a live turn" else ""}"
    }

    /** The profile's models ticked by default, then each kept window or a new one. All of them when none is kept. */
    private fun models(name: String, offered: List<AddModelChoice>): List<AddModelChoice> {
        val options = offered.map { SelectOption(it.id, it.label, "${it.id} · ${it.contextWindow} tokens") }
        val outcome = prompts.pickModels("Models for $name", options, offered.map { it.id }.toSet())
        val chosen = when (outcome) {
            is MultiSelectOutcome.Chosen -> offered.filter { it.id in outcome.values }
            MultiSelectOutcome.Cancelled -> offered
        }.ifEmpty { offered }
        if (prompts.frame.confirm("Keep these context windows for $name?", true)) return chosen
        return chosen.map { it.copy(contextWindow = window(it)) }
    }

    /** A blank answer keeps the window; anything not a positive whole number is asked again, then kept. */
    private fun window(model: AddModelChoice): Long {
        repeat(WINDOW_ATTEMPTS) {
            val answer = line("Context window for ${model.id} (tokens):", model.contextWindow.toString())
            answer.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
            println("  a context window is a positive whole number of tokens, not '$answer'")
        }
        return model.contextWindow
    }

    /** The live turn for each landed plan that asked for one, once setup has restarted the daemon and signed in: one
     *  turn on the gateway on its provider's selector, as `claude` sends it. */
    fun checkLive(landed: List<String>, topology: Topology, env: EnvReader): Boolean {
        var complete = true
        landed.filter { answers[it]?.live == true }.forEach { name ->
            val key = profiles.find(name)?.head?.key ?: name
            val selector = topology.providers[key]?.let { ConfiguredHeadSelector.forProvider(key, it) }
            if (selector == null) {
                prompts.frame.step("No model available for the requested live turn on $key. Run: splice status")
                complete = false
                return@forEach
            }
            val (ok, said) = Cancellables.runCatchingBestEffort { liveTurn(key, selector, env) }.fold(
                onSuccess = { it.ok to it.detail },
                onFailure = { failure ->
                    HandledFailures.record("cli.setup_head_choices.live_turn", failure)
                    false to "the check could not run"
                },
            )
            if (!ok) complete = false
            prompts.frame.step("${if (ok) "✓" else "✗"} live turn $key: $said")
        }
        return complete
    }
}
