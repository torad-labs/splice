// NEW: what CapabilityLook reads of the optional things splice works beside, as plain values: the doctor's tools rows
// (CapabilityTools), the upgrade's and `splice setup --update`'s gaps (CapabilityGaps) and setup's report read these
// and nothing else, so each can be built by hand in a test.
package splice.setup.capability

import splice.core.mcp.McpHarness
import splice.desktop.seatd.SeatdChoice
import splice.desktop.setup.DesktopMode
import splice.lifecycle.seatd.SeatdAnswer
import splice.sessions.peercontrol.CodexHooksReading
import splice.storage.install.SeatdOnMachine
import java.nio.file.Path

/** Claude Desktop: its [program] (null when not installed), the [mode] splice has it in, whether `claude-splice`
 *  ([sideBySideCli]) and the `Claude (Splice)` app launcher ([sideBySideApp]) are installed, and what Claude Code's
 *  managed settings say for its Code tab ([managed], null where they were not read). [managedDesktop] is whether a
 *  managed Claude Desktop configuration exists, which decides every profile's provider, Claude (Splice)'s too. */
public data class DesktopFacts(
    public val program: Path?,
    public val mode: DesktopMode,
    public val sideBySideCli: Boolean,
    public val sideBySideApp: Boolean,
    public val managed: WrapperSettings? = null,
    public val managedDesktop: Boolean = false,
    public val nativeCode: Boolean = false,
) {
    /** Whether Claude (Splice) gateway mode is there to offer: Desktop is installed and splice does not run it yet.
     *  A configuration of the person's own applied in the regular app ([DesktopMode.OTHER], unmanaged) is no reason to
     *  stay quiet, since Claude (Splice) keeps a profile of its own and leaves that one applied. Until Dec 9, 2026
     *  the installer, `splice setup` and `splice setup --update` said nothing of Desktop to anyone who had one. */
    public fun offersGateway(): Boolean = program != null && when (mode) {
        DesktopMode.OFF, DesktopMode.STANDARD -> true
        DesktopMode.OTHER -> !managedDesktop
        DesktopMode.APP, DesktopMode.SIDE_BY_SIDE -> false
    }
}

/** The other harnesses: Antigravity's [agy] and [codex] on the PATH (null when absent), whether the Antigravity
 *  [geminiShim] is laid, the harnesses whose MCP file already points at splice ([synced]), and what `~/.codex/hooks.json`
 *  holds when Codex is installed ([codexHooks]). */
public data class HarnessFacts(
    public val agy: Path?,
    public val codex: Path?,
    public val geminiShim: Boolean,
    public val synced: Set<McpHarness>,
    public val codexHooks: CodexHooksReading? = null,
)

/** The MCP hub: whether this is [linux], the hub's front is installed with sharing not turned off ([on]), and
 *  `systemctl` and `systemd-run` are both on the PATH ([systemd]), which the hub runs under. */
public data class HubFacts(val linux: Boolean, val on: Boolean, val systemd: Boolean)

/** Everything [CapabilityLook] read, and `[daemon] auto_update` as splice.toml says it (null: the file never said). */
public data class Capabilities(
    public val desktop: DesktopFacts,
    public val harness: HarnessFacts,
    public val hub: HubFacts,
    public val autoUpdate: Boolean?,
    public val seatd: SeatdOnMachine.Found? = null,
    public val seatdReady: Boolean = false,
    public val seatdSaid: SeatdAnswer? = null,
    public val seatdChoice: SeatdChoice? = null,
)
