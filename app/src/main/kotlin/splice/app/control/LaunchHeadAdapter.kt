// NEW: LAYOUT-01 — control-owned adapters from ManagedHead and the control audit into the narrow launch
// contract, so the launch feature serves /launch, the Claude head's wrap and the resume hook without
// importing ManagedHead or any other control-plane record.
package splice.app.control

import splice.app.control.api.ControlAudit
import splice.app.control.api.HeadResolver
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.CLAUDE_SPLICE_COMMAND
import splice.launch.LaunchAudit
import splice.launch.LaunchHead
import splice.launch.LaunchHeads
import splice.storage.retired.CommandRetirements
import java.nio.file.Path

internal object LaunchHeadAdapter {
    fun adapt(head: ManagedHead): LaunchHead = LaunchHead(
        head = head.head,
        auth = head.auth,
        spec = head.launchSpec,
        catalog = head.statusline.catalog,
        keyPresence = head.authSurface.keyPresence,
    )

    /** Every lookup reads [heads] and [resolver] per call; `targets` is the resolver's own launchable-
     *  head precedence, so /launch resolves a name exactly as the rest of the control plane does. */
    fun heads(heads: Map<String, ManagedHead>, resolver: HeadResolver): LaunchHeads = object : LaunchHeads {
        override fun all(): List<LaunchHead> = heads.values.map(::adapt)

        override fun byKey(key: String): LaunchHead? = heads[key]?.let(::adapt)

        override fun targets(name: String): List<LaunchHead> = resolver.launchTargets(name).map(::adapt)
    }

    /** head-catalog (gw-retire): what a launch of [name] is told, before Claude Code starts and before anything of its
     *  head is read or written, when `splice claude retire` retired its command (a stale link, or a shell's hash of
     *  it); null for every other name. `claude` and `claude-splice` (`splice launch claude`) are never refused here:
     *  on the Splice gateway they are the door launchers, even if an old `[heads.claude-splice]` was once retired. */
    fun retired(name: String, stateDir: Path): String? {
        if (name == CLAUDE_COMMAND || name == CLAUDE_SPLICE_COMMAND) return null
        val records = CommandRetirements(stateDir)
        return records.of(name)?.let(records::refusal)
    }

    fun audit(audit: ControlAudit): LaunchAudit = object : LaunchAudit {
        override fun launched(key: String, argv: List<String>) = audit.launch(key, argv)

        override fun warned(message: String) = audit.warning(message)

        override fun refused(key: String, reason: String) = audit.launchRefused(key, reason)
    }
}
