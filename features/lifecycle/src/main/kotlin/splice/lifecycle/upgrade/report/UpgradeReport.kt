// NEW: what an upgrade changes on a machine, in one shape for its three readers. `splice upgrade --check` prints it
// before anything changes, the upgrade prints it once the new release serves and keeps it in splice's state folder,
// and `splice upgrade --report` prints what was kept. A change carries the line the person is shown for it, so the
// plan, the printed lines and the kept report can be held against each other.
package splice.lifecycle.upgrade.report

import kotlinx.serialization.Serializable

/** One thing the upgrade changes on this machine: [id] names it the same way in the plan and in the report, and
 *  [says] is the line the person is shown for it. */
@Serializable
public data class UpgradeChange(val id: String, val says: String)

/** What upgrading to this build changes on this machine ([changes]), and what it finds in splice.toml and leaves to
 *  the person ([waiting], a line each). */
public data class UpgradePlan(
    val changes: List<UpgradeChange> = emptyList(),
    val waiting: List<String> = emptyList(),
)

/** This machine as the upgrade would find it. The executable hands it in: it holds the reader of splice.toml. */
public fun interface UpgradePlanning {
    public fun plan(): UpgradePlan
}

/** The report as it is kept: the release the machine came [from] (null when none was recorded), the one it went
 *  [to], and when. No field has a default, so every one is written. */
@Serializable
internal data class KeptReport(
    val schema: Int,
    val from: String?,
    val to: String,
    val at: String,
    val changes: List<UpgradeChange>,
    val waiting: List<String>,
)

/** `splice upgrade --check --json`: the plan beside the installed release and the newest one ([latest] is null when
 *  it could not be read). */
@Serializable
internal data class PlanAnswer(
    val installed: String,
    val latest: String?,
    val changes: List<UpgradeChange>,
    val waiting: List<String>,
)

/** `splice upgrade --report --json`: the kept report and the [path] it is kept at. */
@Serializable
internal data class ReportAnswer(
    val path: String,
    val from: String?,
    val to: String,
    val at: String,
    val changes: List<UpgradeChange>,
    val waiting: List<String>,
)

internal const val REPORT_SCHEMA = 1
