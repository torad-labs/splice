// NEW: opens Splice Console's Accounts page for bare `splice login`, kept in its own file so LoginCommand stays
// focused on head/CLI sign-in dispatch without importing splice.app.cli.status (concentration).
package splice.setup.auth

import splice.core.util.EnvReader
import splice.setup.SetupHost
import splice.setup.status.ConsoleCommand

/** Opens Splice Console's Accounts page (`splice console`), injected so bare `splice login` is testable headless. */
internal fun interface ConsoleAccountsOpen {
    operator fun invoke(openBrowser: Boolean): Boolean
}

/** Production opener delegating to [ConsoleCommand.open], falling back to printing the URL when headless on Linux. */
internal class DefaultConsoleAccountsOpen(
    private val host: SetupHost,
    private val env: EnvReader,
) : ConsoleAccountsOpen {
    override fun invoke(openBrowser: Boolean): Boolean =
        ConsoleCommand(out = host.out).open(env, host.daemon, host.err, openBrowser && hasDisplay())

    private fun hasDisplay(): Boolean {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("nux")) return true
        return !env("DISPLAY").isNullOrBlank() || !env("WAYLAND_DISPLAY").isNullOrBlank()
    }
}
