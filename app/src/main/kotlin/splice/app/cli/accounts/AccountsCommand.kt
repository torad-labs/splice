// `splice accounts [--available] [--json]`: shows live availability of logged-in providers and ready models.
package splice.app.cli.accounts

import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilitySummaryText
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText

/** Renders live provider and account availability from the running daemon. */
internal class AccountsCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput = TerminalOutput(::println),
    private val err: TerminalOutput = TerminalOutput(System.err::println),
    private val availability: AvailabilitySource = DaemonAvailabilitySource(env),
    private val times: LocalTimeText = LocalTimeText(),
) {
    private val formatter = AvailabilitySummaryText(times)

    fun run(availableOnly: Boolean, json: Boolean): Boolean {
        val report = availability.read()
        if (report == null) {
            err.line("splice: the daemon gave no account availability; `splice status` says whether it is running")
            return false
        }
        val shown = if (availableOnly) report.filterAvailable() else report
        if (json) {
            out.line(AccountAvailabilityJson.encodeString(shown))
        } else {
            formatter.tableLines(report, availableOnly).forEach(out::line)
        }
        return true
    }
}
