// The doctor rows for budgets.json: one per budget that is not in force, and one while the file does not parse and no
// budget applies. Read from the file the daemon reads, so the rows are right with the daemon stopped too. WARN: every
// turn is still served, only without the cap someone wrote.
package splice.diagnostics.doctor

import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.topology.TopologyStatePaths
import splice.usage.budgets.BUDGETS_FILE
import splice.usage.budgets.BudgetStore

internal class DoctorBudgetChecks(private val env: EnvReader) {

    internal fun budgetChecks(topology: Topology): List<DoctorCheck> {
        val file = TopologyStatePaths(env).of(topology).stateDir.resolve(BUDGETS_FILE)
        val read = BudgetStore(file, log = {}).read()
        val unreadable = read.unreadable?.let { finding(it, "fix the JSON in $file") }
        return listOfNotNull(unreadable) + read.wrongRows.map { finding(it.reason, "fix or remove the row in $file") }
    }

    private fun finding(detail: String, fix: String): DoctorCheck =
        DoctorCheck("budgets", CheckStatus.WARN, detail, fix)
}
