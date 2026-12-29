package splice.setup.testing

import splice.core.terminal.TerminalOutput
import splice.daemonclient.MgmtKeyRead
import splice.oauth.BrowserOpener
import splice.setup.status.ConsoleCommand
import splice.setup.status.ConsoleOpened
import java.nio.file.Path

/** `splice console` against a control port that already answers, with [browser] standing in for the person's own. */
public class ConsoleOpening(browser: BrowserOpener, out: TerminalOutput) {
    private val command = ConsoleCommand(browser = browser, out = out)

    public fun openOn(port: Int, key: MgmtKeyRead, stateDir: Path, openBrowser: Boolean): Boolean =
        command.openOn(port, key, stateDir, openBrowser) != ConsoleOpened.NOTHING
}
