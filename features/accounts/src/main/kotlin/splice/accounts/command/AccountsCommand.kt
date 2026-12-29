// `splice accounts [--available] [--json]`: shows live availability of logged-in providers and ready models.
package splice.accounts.command

import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilitySummaryText
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText

/** Renders live provider and account availability from the running daemon. */
public class AccountsCommand(
    env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val availability: AvailabilitySource = DaemonAvailabilitySource(env, err),
    private val times: LocalTimeText = LocalTimeText(),
) {
    private val formatter = AvailabilitySummaryText(times)

    public fun run(availableOnly: Boolean, json: Boolean): Boolean {
        val report = availability.read()
        if (report == null) {
            err.line("splice: the daemon gave no account availability; `splice status` says whether it is running")
            return false
        }
        if (json) {
            val shown = if (availableOnly) report.filterAvailable() else report
            out.line(AccountAvailabilityJson.encodeString(shown))
        } else {
            formatter.tableLines(report, availableOnly).forEach(out::line)
        }
        return true
    }
}
