// Guided Claude Desktop onboarding offer (`splice offer-desktop` / interactive `splice upgrade --aftercare`):
// reassures users up front that their default setup stays intact, stays quiet/non-blocking when unattended,
// and installs seatd + enables Desktop in one smooth flow when accepted.
package splice.app.cli.setup

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.capability.DesktopFacts
import splice.app.cli.desktop.SetupFallback
import splice.app.desktop.setup.DesktopMode
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdRehearsal
import splice.terminal.ConfirmPrompt
import splice.terminal.Spinner
import splice.terminal.WizardFrame
import java.nio.file.Path

class DesktopOfferCommandTest(@param:TempDir private val home: Path) {
    private val share = home.resolve("share")
    private val state = home.resolve("state")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve("config").toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }

    @Test
    fun `interactive offer reassures user up front and installs seatd plus Desktop on accept`() = inHome {
        val said = StringBuilder()
        val seatd = SeatdRehearsal(env).installer()
        var desktopEnabled = false
        val cmd = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = true, answer = true),
            seatd = seatd,
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.OFF) },
            providersProbe = ProvidersConfiguredProbe { true },
            desktopOn = DesktopOn {
                desktopEnabled = true
                true
            },
            setupRunner = SetupFallback { error("setup not needed when providers exist") },
        )
        assertEquals(0, cmd.run(showOnly = false))
        assertTrue("Claude (Splice) gateway mode" in said, said.toString())
        assertTrue("splice desktop off" in said, said.toString())
        assertTrue("splice launch claude-desktop" in said, said.toString())
        assertTrue(seatd.installed() != null, said.toString())
        assertTrue(desktopEnabled, said.toString())
    }

    @Test
    fun `interactive offer leaves Desktop and seatd untouched when declined`() = inHome {
        val said = StringBuilder()
        val seatd = SeatdRehearsal(env).installer()
        var desktopEnabled = false
        val cmd = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = true, answer = false),
            seatd = seatd,
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.OFF) },
            providersProbe = ProvidersConfiguredProbe { true },
            desktopOn = DesktopOn {
                desktopEnabled = true
                true
            },
            setupRunner = SetupFallback { error("unused") },
        )
        assertEquals(0, cmd.run(showOnly = false))
        assertTrue("Claude (Splice) gateway mode" in said, said.toString())
        assertTrue("Left Claude Desktop unchanged" in said, said.toString())
        assertFalse(desktopEnabled)
        assertEquals(null, seatd.installed())
    }

    @Test
    fun `showOnly and non-interactive runs never prompt and quietWhenUnattended stays silent`() = inHome {
        val said = StringBuilder()
        val cmd = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = false, answer = false),
            seatd = SeatdRehearsal(env).installer(),
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.OFF) },
            providersProbe = ProvidersConfiguredProbe { true },
            desktopOn = DesktopOn { error("must not run non-interactively") },
            setupRunner = SetupFallback { error("must not run non-interactively") },
        )
        assertEquals(0, cmd.run(showOnly = true))
        assertTrue("Claude (Splice) gateway mode" in said, said.toString())
        assertTrue("splice desktop on" in said, said.toString())

        said.clear()
        assertEquals(0, cmd.run(showOnly = false, quietWhenUnattended = true))
        assertEquals("", said.toString())
    }

    @Test
    fun `no-ops silently when Claude Desktop is absent or already enabled in app mode`() = inHome {
        val said = StringBuilder()
        val absent = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = true, answer = true),
            seatd = SeatdRehearsal(env).installer(),
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.OFF, program = null) },
            providersProbe = ProvidersConfiguredProbe { true },
            desktopOn = DesktopOn { error("not expected") },
            setupRunner = SetupFallback { error("not expected") },
        )
        assertEquals(0, absent.run(showOnly = false))
        assertEquals("", said.toString())

        val alreadyOn = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = true, answer = true),
            seatd = SeatdRehearsal(env).installer(),
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.APP) },
            providersProbe = ProvidersConfiguredProbe { true },
            desktopOn = DesktopOn { error("not expected") },
            setupRunner = SetupFallback { error("not expected") },
        )
        assertEquals(0, alreadyOn.run(showOnly = false))
        assertEquals("", said.toString())
    }

    @Test
    fun `fresh install without providers offers running splice setup with reassurance`() = inHome {
        val said = StringBuilder()
        var setupRan = false
        val cmd = DesktopOfferCommand(
            env = env,
            prompts = prompts(said, console = true, answer = true),
            seatd = SeatdRehearsal(env).installer(),
            desktopProbe = DesktopFactsProbe { desktop(DesktopMode.OFF) },
            providersProbe = ProvidersConfiguredProbe { false },
            desktopOn = DesktopOn { error("needs provider first") },
            setupRunner = SetupFallback {
                setupRan = true
                true
            },
        )
        assertEquals(0, cmd.run(showOnly = false))
        assertTrue("Claude (Splice) gateway mode" in said, said.toString())
        assertTrue(setupRan)
    }

    @Test
    fun `no-ops silently when already in isolated SIDE_BY_SIDE gateway mode and offers upgrade for STANDARD`() =
        inHome {
            val said = StringBuilder()
            val seatd = SeatdRehearsal(env).installer()
            val alreadyIsolated = DesktopOfferCommand(
                env = env,
                prompts = prompts(said, console = true, answer = true),
                seatd = seatd,
                desktopProbe = DesktopFactsProbe { desktop(DesktopMode.SIDE_BY_SIDE) },
                providersProbe = ProvidersConfiguredProbe { true },
                desktopOn = DesktopOn { error("SIDE_BY_SIDE is already enabled") },
                setupRunner = SetupFallback { error("not expected") },
            )
            assertEquals(0, alreadyIsolated.run(showOnly = false))
            assertEquals("", said.toString())

            var desktopEnabled = false
            val legacyStandard = DesktopOfferCommand(
                env = env,
                prompts = prompts(said, console = true, answer = true),
                seatd = seatd,
                desktopProbe = DesktopFactsProbe { desktop(DesktopMode.STANDARD) },
                providersProbe = ProvidersConfiguredProbe { true },
                desktopOn = DesktopOn {
                    desktopEnabled = true
                    true
                },
                setupRunner = SetupFallback { error("providers already configured") },
            )
            assertEquals(0, legacyStandard.run(showOnly = false))
            assertTrue("older Code-tab door to Claude (Splice) gateway mode" in said, said.toString())
            assertTrue(desktopEnabled, said.toString())
        }

    private fun desktop(mode: DesktopMode, program: Path? = Path.of("/usr/bin/claude-desktop")) = DesktopFacts(
        program = program,
        mode = mode,
        sideBySideCli = false,
        sideBySideApp = false,
    )

    private fun prompts(said: StringBuilder, console: Boolean, answer: Boolean): SetupPrompts = SetupPrompts(
        frame = WizardFrame(
            out = said,
            ask = ConfirmPrompt { question, _ ->
                said.appendLine(question)
                if (!console) error("must not prompt when non-interactive")
                answer
            },
        ),
        spinner = Spinner(tty = false),
        hasConsole = { console },
    )

    private fun inHome(block: suspend () -> Unit) = UserHome.within(home) { runTest { block() } }
}
