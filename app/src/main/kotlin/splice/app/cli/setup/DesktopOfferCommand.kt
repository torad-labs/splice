// Guided Claude Desktop onboarding offer shared by interactive `install.sh` and `splice upgrade --aftercare`.
// Reassures users up front that enabling Desktop support preserves their default setup and reverts cleanly via
// `splice desktop off`, then installs seatd (if missing), enables Desktop, and installs the Code-tab wrapper.
package splice.app.cli.setup

import splice.app.capability.CapabilityLook
import splice.app.capability.DesktopFacts
import splice.app.cli.desktop.DESKTOP_REASSURANCE
import splice.app.cli.desktop.DesktopCommand
import splice.app.cli.desktop.SetupFallback
import splice.app.desktop.setup.DesktopMode
import splice.app.seatd.SeatdChoice
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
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
    private val env: EnvReader = EnvReader(System::getenv),
    private val prompts: SetupPrompts = SetupPrompts(),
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
                val topology = TopologyLoader.parse(Files.readString(path))
                topology.providers.isNotEmpty() || topology.heads.isNotEmpty()
            }
        }
            .onFailure { HandledFailures.record("cli.desktop_offer.read_topology", it) }
            .getOrDefault(false)
    },
    private val desktopOn: DesktopOn = DesktopOn { DesktopCommand(env).run(listOf("on", "--yes")) == 0 },
    private val setupRunner: SetupFallback = SetupFallback { SetupCommand(env = env).setup() },
) {
    private val seatdStep = SetupSeatd(prompts, env, seatd)

    suspend fun run(showOnly: Boolean, quietWhenUnattended: Boolean = false): Int {
        val desktop = desktopProbe.read()
        if (desktop.program == null || desktop.mode !in OFFERABLE_MODES) return 0
        if (showOnly || !prompts.hasConsole()) {
            if (!quietWhenUnattended) {
                prompts.frame.step("Claude Desktop detected. $DESKTOP_REASSURANCE")
                prompts.frame.step("To turn on Claude Desktop support later, run: splice desktop on")
            }
            return 0
        }
        prompts.frame.step(DESKTOP_REASSURANCE)
        return if (providersProbe.hasProviders()) {
            offerEnableNow(desktop.mode)
        } else {
            offerSetupForDesktop()
        }
    }

    private suspend fun offerEnableNow(mode: DesktopMode): Int {
        val question = when (mode) {
            DesktopMode.STANDARD -> "Move Claude Desktop to full Splice support now (`splice desktop on`)?"
            DesktopMode.SIDE_BY_SIDE ->
                "Move Claude Desktop from side-by-side to full Splice gateway mode now (`splice desktop on`)?"
            DesktopMode.OFF, DesktopMode.APP, DesktopMode.OTHER ->
                "Turn on Claude Desktop support now (`splice desktop on`)?"
        }
        if (!prompts.frame.confirm(question, false)) {
            prompts.frame.step(
                "Left Claude Desktop unchanged; run `splice desktop on` anytime, or `splice launch claude-desktop` " +
                    "for side-by-side.",
            )
            return 0
        }
        if (!seatdStep.installed() && !seatdStep.apply(SeatdChoice.OPTED_IN)) {
            prompts.frame.step("Could not install seatd right now; run `splice desktop on` to retry anytime.")
            return 0
        }
        val enabled = Cancellables.runCatchingBestEffort { desktopOn() }.getOrElse { failure ->
            HandledFailures.record("cli.desktop_offer.enable", failure)
            false
        }
        if (!enabled) {
            prompts.frame.step("Could not turn on Claude Desktop support right now; run `splice desktop on` anytime.")
        }
        return 0
    }

    private suspend fun offerSetupForDesktop(): Int {
        val runNow = prompts.frame.confirm(
            "Run `splice setup` now to connect a provider and turn on Claude Desktop support?",
            false,
        )
        if (runNow) {
            Cancellables.runCatchingBestEffort { setupRunner.run() }.onFailure { failure ->
                HandledFailures.record("cli.desktop_offer.setup", failure)
                prompts.frame.step("Run `splice setup` anytime to connect a provider and enable Claude Desktop.")
            }
        } else {
            prompts.frame.step(
                "Left Claude Desktop unchanged; `splice setup` will ask again when you connect a provider, " +
                    "or run `splice desktop on` later.",
            )
        }
        return 0
    }
}

private val OFFERABLE_MODES = setOf(DesktopMode.OFF, DesktopMode.STANDARD, DesktopMode.SIDE_BY_SIDE)
