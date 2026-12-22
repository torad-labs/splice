// Guided Claude Desktop onboarding offer shared by interactive `install.sh` and `splice upgrade --aftercare`.
// Reassures users up front that enabling Desktop support preserves their default setup and reverts cleanly via
// `splice desktop off`, then installs seatd (if missing), enables Desktop, and installs the Code-tab wrapper.
// Enter turns Claude (Splice) gateway mode on (Dec 9, 2026; it was No): the mode keeps a profile of its own and leaves
// the regular app as it is, so on is what an install lands on. Nothing here opens the app: the person does.
package splice.setup.wizard

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.desktop.seatd.SeatdChoice
import splice.desktop.seatd.SeatdConsent
import splice.desktop.setup.DesktopMode
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.setup.SetupHost
import splice.setup.capability.CapabilityLook
import splice.setup.capability.DesktopFacts
import splice.setup.desktop.DESKTOP_REASSURANCE
import splice.setup.desktop.SetupFallback
import splice.topology.TopologyLoader
import java.nio.file.Files

/** Reads Claude Desktop installation and current Splice Desktop mode. */
internal fun interface DesktopFactsProbe {
    fun read(): DesktopFacts
}

/** Reports whether at least one provider is already configured in splice.toml. */
internal fun interface ProvidersConfiguredProbe {
    fun hasProviders(): Boolean
}

internal class DesktopOfferCommand(
    private val host: SetupHost,
    private val env: EnvReader,
    private val prompts: SetupPrompts = SetupPrompts(host.err),
    private val seatd: SeatdCompanion = SeatdInstaller(env),
    private val desktopProbe: DesktopFactsProbe = DesktopFactsProbe {
        CapabilityLook(env, seatd = seatd).read().desktop
    },
    private val providersProbe: ProvidersConfiguredProbe = ProvidersConfiguredProbe {
        Cancellables.runCatchingBestEffort {
            val path = TopologyLoader.configPath(env)
            if (!Files.exists(path)) {
                false
            } else {
                val topology = TopologyLoader.read(path)
                topology.providers.isNotEmpty() || topology.heads.isNotEmpty()
            }
        }
            .onFailure { HandledFailures.record("cli.desktop_offer.read_topology", it) }
            .getOrDefault(false)
    },
    private val desktopOn: DesktopOn = EnableDesktop(host, env),
    private val setupRunner: SetupFallback = SetupFallback { SetupCommand(host, env).setup() },
) {
    private val seatdStep = SetupSeatd(prompts, env, seatd)

    suspend fun run(showOnly: Boolean, quietWhenUnattended: Boolean = false): Int {
        val desktop = desktopProbe.read()
        if (!desktop.offersGateway()) return 0
        val hasProviders = providersProbe.hasProviders()
        if (showOnly || !prompts.hasConsole()) {
            if (!quietWhenUnattended) {
                prompts.frame.step("Claude Desktop detected. $DESKTOP_REASSURANCE")
                prompts.frame.step(if (hasProviders) TURN_ON_LATER else SETUP_TURNS_ON)
            }
            return 0
        }
        prompts.frame.step(DESKTOP_REASSURANCE)
        return if (hasProviders) offerEnableNow(desktop.mode) else offerSetupForDesktop()
    }

    private suspend fun offerEnableNow(mode: DesktopMode): Int {
        val question = when (mode) {
            DesktopMode.STANDARD ->
                "Move Claude Desktop from the older Code-tab door to Claude (Splice) gateway mode now " +
                    "(`splice desktop on`)?"
            DesktopMode.OFF, DesktopMode.APP, DesktopMode.SIDE_BY_SIDE, DesktopMode.OTHER ->
                "Turn on Claude (Splice) gateway mode now (`splice desktop on`)?"
        }
        if (!prompts.frame.confirm(question, true)) {
            prompts.frame.step("Left Claude Desktop unchanged; run `splice desktop on` anytime.")
            return 0
        }
        val companion = when {
            seatdStep.installed() -> SetupSeatd.Result.READY
            SeatdConsent(env).choice() == SeatdChoice.DECLINED -> {
                prompts.frame.step("Splice requires seatd. Run `splice setup --update` to install it.")
                return 1
            }
            else -> seatdStep.prepare(seatdStep.offer(defaultYes = true))
        }
        val enabled = Cancellables.runCatchingBestEffort { desktopOn.enable(companion) }.getOrElse { failure ->
            HandledFailures.record("cli.desktop_offer.enable", failure)
            false
        }
        if (!enabled) {
            prompts.frame.step("Could not turn on Claude Desktop support right now; run `splice desktop on` anytime.")
        }
        return if (enabled) 0 else 1
    }

    private suspend fun offerSetupForDesktop(): Int {
        val runNow = prompts.frame.confirm(
            "Run `splice setup` now to choose a local provider and review Desktop options?",
            true,
        )
        if (runNow) {
            val setup = Cancellables.runCatchingBestEffort { setupRunner.run() }.onFailure { failure ->
                HandledFailures.record("cli.desktop_offer.setup", failure)
                prompts.frame.step("Run `splice setup` anytime to connect a provider and enable Claude Desktop.")
            }
            if (setup.getOrNull() != true) return 1
        } else {
            prompts.frame.step(
                "Left Claude Desktop unchanged; `splice setup` will ask again when you connect a provider, " +
                    "or run `splice desktop on` later.",
            )
        }
        return 0
    }
}

// What an install with no terminal to ask on says next, once a provider is connected.
private const val TURN_ON_LATER = "To turn on Claude Desktop support later, run: splice desktop on"

// The same with no provider connected yet, where `splice desktop on` would refuse: setup connects one, then asks.
private const val SETUP_TURNS_ON = "To connect a local provider, run: splice setup. " +
    "Desktop gateway mode requires available models and your confirmation."
