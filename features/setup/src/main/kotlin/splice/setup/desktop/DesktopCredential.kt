// NEW: desktop-full (docs/specs/desktop-full.md, df-credential). `splice desktop credential`: the program Claude Desktop
// runs as splice's configuration's inferenceCredentialHelper (DesktopPrograms lays the script that runs it). It
// prints the desktop key, alone on one line, to the program that runs it, and exits 0. Desktop runs it at launch and
// whenever its cached credential runs out, maybe before splice's daemon is up, so it reads the key from splice's state
// folder itself, minting one where there is none as the daemon would. On a terminal it prints no key: no person needs
// to read this one, and since `splice desktop on` writes Desktop's configuration itself, splice never shows the
// desktop key on a terminal.
//
// ChatGPT (Splice): `splice desktop credential chatgpt` is the same program for the ChatGPT app, whose provider entry
// names it as its key command (ChatGptConfigToml). It prints that app's own key, by the same rules.
package splice.setup.desktop

import splice.core.terminal.TerminalOutput
import splice.core.util.LogSink
import splice.desktop.chatgpt.ChatGptKey
import splice.desktop.record.DesktopKey
import splice.sessions.command.hook.STDOUT_FD
import splice.sessions.command.hook.StreamDevice
import splice.sessions.command.hook.StreamTerminal
import java.nio.file.Path

internal class DesktopCredential(
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val stdout: StreamTerminal = StreamDevice(STDOUT_FD),
) {
    private val log = LogSink { line -> err.line(line.trimEnd()) }

    /** The key in [keyFile] printed for the program that runs this, or exit 1 with no key on a terminal. */
    fun run(keyFile: Path): Int = if (refused(ON_TERMINAL)) 1 else printed(DesktopKey(keyFile, log).get())

    /** The ChatGPT app's key in [keyFile], printed by the same rules. */
    fun chatgpt(keyFile: Path): Int =
        if (refused(CHATGPT_ON_TERMINAL)) 1 else printed(ChatGptKey(keyFile, log).get())

    /** Whether stdout is a terminal, which is told [words] and no key. */
    private fun refused(words: String): Boolean {
        if (!stdout.isTerminal()) return false
        err.line(words)
        return true
    }

    private fun printed(key: String): Int {
        out.line(key)
        return 0
    }
}

private const val ON_TERMINAL = "splice desktop credential: this is Claude Desktop's credential helper; it " +
    "prints the desktop key only to the program that runs it"

private const val CHATGPT_ON_TERMINAL = "splice desktop credential chatgpt: this is the ChatGPT app's key command; " +
    "it prints the app's key only to the program that runs it"
