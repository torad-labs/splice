// NEW: what `splice upgrade` finds in splice.toml and does not move, for its plan and its report: every finding this
// build has on the file, in the words `splice check-config` prints. The upgrade moves nothing by itself yet, so its
// plan has no changes; what it would otherwise pass over in silence is listed here instead.
package splice.app

import splice.app.daemon.ConfigPreflight
import splice.core.util.EnvReader
import splice.lifecycle.upgrade.report.UpgradePlan
import splice.lifecycle.upgrade.report.UpgradePlanning

internal class UpgradeLeftToPerson(private val env: EnvReader) : UpgradePlanning {
    override fun plan(): UpgradePlan {
        val seen = ConfigPreflight(env).inspect()
        return UpgradePlan(waiting = refused(seen.refusal) + seen.warnings.map { it.text() } + seen.offLines())
    }

    /** A refusal is a heading and a finding on each line under it; a file that cannot be read is one line. */
    private fun refused(refusal: String?): List<String> {
        val lines = refusal?.lines().orEmpty().filter(String::isNotBlank)
        return if (lines.size > 1) lines.drop(1).map { it.trim().removePrefix("- ") } else lines
    }
}
