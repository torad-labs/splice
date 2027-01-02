// NEW: the three places a person reads what an upgrade changes: the plan before it (`splice upgrade --check`), the
// lines it prints once the new release serves, and the report it keeps (`splice upgrade --report`). One report is
// kept, for the release the machine is on; running the same release's aftercare again says it again and rewrites
// nothing.
package splice.lifecycle.upgrade.report

import splice.core.json.SpliceJson
import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.lifecycle.upgrade.UPGRADE_PAD
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal class UpgradeReports(
    private val output: TerminalOutput,
    private val file: Path,
    private val planning: UpgradePlanning,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    /** `--check`: what upgrading would change here, in words. Nothing is written. */
    fun sayPlan() {
        val plan = planning.plan()
        plan.changes.forEach { line("would move", it.says) }
        if (plan.changes.isEmpty()) line("plan", "nothing on this machine needs moving")
        sayWaiting(plan.waiting)
    }

    /** `--check --json`: the same plan as data, beside the [installed] release and the [latest] one. */
    fun sayPlanJson(installed: String, latest: String?) {
        val plan = planning.plan()
        val answer = PlanAnswer(installed, latest, plan.changes, plan.waiting)
        output.line(SpliceJson.pretty.encodeToString(PlanAnswer.serializer(), answer))
    }

    /** Once the new release serves: keeps what the upgrade [from] one release [to] another changed, and says it with
     *  where it is kept. A report already kept for [to] is said again as it is. */
    fun keep(from: String?, to: String) {
        val kept = read()?.takeIf { it.to == to } ?: written(from, to)
        sayDone(kept, "$GREEN✓$RESET ")
    }

    /** `--report [--json]`: the kept report; false, with how to see a plan instead, when none is kept. */
    fun show(asJson: Boolean): Boolean {
        val kept = read()
        if (kept == null) {
            output.line("splice upgrade --report: no upgrade has kept a report on this machine yet ($file)")
            output.line("  `splice upgrade --check` prints what the next upgrade would change")
            return false
        }
        if (asJson) {
            val answer = ReportAnswer(file.toString(), kept.from, kept.to, kept.at, kept.changes, kept.waiting)
            output.line(SpliceJson.pretty.encodeToString(ReportAnswer.serializer(), answer))
            return true
        }
        output.line("Upgrade ${kept.from?.let { "from $it " }.orEmpty()}to ${kept.to}, ${kept.at}")
        sayDone(kept, "")
        return true
    }

    private fun sayDone(kept: KeptReport, mark: String) {
        kept.changes.forEach { line("moved", it.says, mark) }
        if (kept.changes.isEmpty()) line("moved", "nothing needed moving", mark)
        sayWaiting(kept.waiting)
        line("report", file.toString())
    }

    private fun line(label: String, text: String, mark: String = "") {
        output.line("  $mark${label.padEnd(UPGRADE_PAD)} $text")
    }

    private fun sayWaiting(waiting: List<String>) {
        if (waiting.isEmpty()) return
        val count = "${waiting.size} finding(s) in splice.toml that the upgrade does not move:"
        line("left to you", count, "$YELLOW!$RESET ")
        waiting.forEach { output.line("      - $it") }
        output.line("      `splice check-config --fix` offers each one's fix")
    }

    private fun written(from: String?, to: String): KeptReport {
        val plan = planning.plan()
        val at = Instant.ofEpochMilli(clock()).toString()
        val report = KeptReport(REPORT_SCHEMA, from, to, at, plan.changes, plan.waiting)
        SecureFile.writeAtomic0600(file, SpliceJson.pretty.encodeToString(KeptReport.serializer(), report) + "\n")
        return report
    }

    /** The kept report, or null when there is none or it cannot be read as one, which is recorded. */
    private fun read(): KeptReport? {
        if (!Files.isRegularFile(file)) return null
        return Cancellables.runCatchingBestEffort {
            SpliceJson.ignoreUnknown.decodeFromString(KeptReport.serializer(), Files.readString(file))
        }.onFailure { HandledFailures.record("lifecycle.upgrade_report.read", it) }.getOrNull()
    }
}

internal const val UPGRADE_REPORT_FLAG = "--report"
internal const val UPGRADE_CHECK_FLAG = "--check"
internal const val UPGRADE_JSON_FLAG = "--json"
