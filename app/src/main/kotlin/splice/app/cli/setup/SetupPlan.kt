// NEW: what `splice setup`'s questions end in (WizardAnswer) and the answers beyond plans and launchers (SetupExtras).
// Split from SetupCommand.kt (Nov 23, 2026, concentration).
package splice.app.cli.setup

import splice.app.seatd.SeatdChoice
import splice.terminal.WizardFrame
import java.nio.file.Path

/** What the wizard's questions end in: a plan the operator said go to, or the reason it ends without installing. */
internal sealed class WizardAnswer {
    class Cancelled(val reason: String) : WizardAnswer()

    class Plan(
        val path: Path,
        val launchers: SetupLaunchers,
        val launcherChoice: LauncherChoice,
        val picker: SetupHeads,
        val heads: List<String>,
        val extras: SetupExtras,
        val agyBinary: Path? = null,
    ) : WizardAnswer()
}

/** The wizard's answers beyond plans and launchers: the [local] model step, [share] (`[daemon] mcp_share` and the
 *  optional MCP import and harness sync), [codexHooks] (`~/.codex/hooks.json` peer hooks), the [modes] turned on,
 *  whether [autoUpdate] was turned on, optional [seatd] consent, and whether [enableDesktop] runs `splice desktop on`. */
internal data class SetupExtras(
    val local: Boolean,
    val share: McpSetupAnswer,
    val modes: List<String>,
    val autoUpdate: Boolean,
    val codexHooks: CodexHooksChoice = CodexHooksChoice(),
    val seatd: SeatdChoice? = null,
    val enableDesktop: Boolean = false,
)

/** The result of an update offer, for the closing summary. */
internal enum class SetupOffer { NOTHING, DECLINED, DONE }

/** Renders the green or yellow closing footer for `splice setup --update`. */
internal object UpdateFooter {
    fun print(frame: WizardFrame, open: Int) {
        when (open) {
            0 -> frame.outro("Up to date.")
            1 -> frame.outroWarn("1 open item listed above.")
            else -> frame.outroWarn("$open open items listed above.")
        }
    }
}
