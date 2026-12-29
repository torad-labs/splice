// NEW: V4-176 — the wizard's terminal seams as ONE bundle.
//
// WHY, and it is the constructor-width wall's own remedy rather than a tidy-up: SetupCommand sat at
// exactly 12 injected seams, and V4-175's two (the lane question and the wrap call) put it at 14 —
// "over 12 params / 6 subsystems", which detekt cannot see because it ignores defaulted parameters,
// which is why that wall exists. The wall offers two answers and names decomposition first.
//
// THE SPLIT IS REAL, not arithmetic. Everything here is HOW THE WIZARD TALKS TO A TERMINAL: it
// paints a frame, asks a question, spins, and knows whether anyone is watching. Every one of them is
// replaced together in a test (a StringBuilder, canned answers, a non-TTY spinner) and never one at
// a time, which is the signal that they were always one collaborator passed as six. What stays on
// SetupCommand is the other kind: things that CHANGE THE MACHINE — install, add a profile, restart,
// sign in, wrap.
//
// A data class, so detekt's LongParameterList exemption applies for the same reason HeadStores has
// one: a bundle of named values is not a wide function.
package splice.setup.wizard

import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.terminal.ChoicePrompt
import splice.terminal.ConsoleLineReader
import splice.terminal.ConsolePresence
import splice.terminal.KeyReader
import splice.terminal.LineReader
import splice.terminal.MultiSelectPrompt
import splice.terminal.Spinner
import splice.terminal.TerminalMode
import splice.terminal.WizardFrame

internal data class SetupPrompts(
    /** Where an answer that could not be saved is said. */
    val err: TerminalOutput,
    val frame: WizardFrame = WizardFrame(),
    /** The tick list of plans to connect: the wizard's first question. */
    val pickHeads: HeadPicker = HeadPicker { options, initial ->
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out)
            .ask("Plans to connect", options, initial, minimum = 0)
    },
    /** A ticked head's models to write (spec section 1), at least one. */
    val pickModels: ModelPicker = ModelPicker { question, options, initial ->
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out)
            .ask(question, options, initial, minimum = 1)
    },
    /** Optional side-by-side launchers (`claude-splice` CLI shortcut + OS Applications folder launcher). */
    val pickLaunchers: HeadPicker = HeadPicker { options, initial ->
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out)
            .ask("Side-by-side launchers (Enter installs what is ticked, Space unticks)", options, initial, minimum = 0)
    },
    /** Optional harnesses to sync Splice MCP servers to (`claude`, `agy`, `codex`). */
    val pickMcpHarnesses: HeadPicker = HeadPicker { options, initial ->
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out)
            .ask("Harnesses to sync with Splice MCP (Enter to skip)", options, initial, minimum = 0)
    },
    val spinner: Spinner = Spinner(),
    /** Whether anyone is watching: it decides which heads start ticked, never what is offered. */
    val hasConsole: ConsolePresence = ConsolePresence { System.console() != null },
    val readLine: LineReader = ConsoleLineReader,
) {
    fun seatd(env: EnvReader, installer: SeatdCompanion = SeatdInstaller(env)): SetupSeatd =
        SetupSeatd(env, installer, TerminalOutput { frame.step(it) }, recovery(), hasConsole())

    /** Numbered interactive choice helper wired to this prompt bundle's frame and console. */
    fun recovery(): ChoicePrompt = ChoicePrompt(
        out = TerminalOutput { frame.step(it) },
        interactive = hasConsole,
        readLine = readLine,
    )
}
