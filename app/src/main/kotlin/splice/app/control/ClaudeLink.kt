// NEW: door-default (docs/specs/door-default.md, decisions 1 and 8). `splice claude door` puts the terminal's `claude`
// on the door, and a `claude` that is not linked to splice never asks splice how to launch, so the move links it the
// way `splice setup` does: the daemon's one wrap (LaunchService.wrap, the one /api/claude-head/wrap acts on), which
// swaps the `claude` on PATH for splice's launcher and writes nothing in ~/.claude. A `claude` already linked is left
// as it is. The command sends its shell's PATH, so a Claude Code installed outside the install's bin folder is linked
// there too, and the move is refused, with nothing changed, when there is no Claude Code to link. A shell that would
// not run the link is told so in the same answer, with the line that changes it, and the move still happens.
package splice.app.control

import splice.client.wrap.CallerPath
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapResult
import splice.client.wrap.WrappedHead
import splice.core.wire.HttpStatus
import splice.desktop.setup.DesktopAct
import java.nio.file.Path

/** The daemon's wrap of `claude`, read at each use; null on a control plane that launches nothing. */
internal fun interface DaemonWrap {
    operator fun invoke(): WrappedHead?
}

internal class ClaudeLink(private val wrap: DaemonWrap) {

    /** `claude` linked to splice for a shell whose PATH is [path] (null when no shell sent one): done, with where it
     *  is, the Claude Code it starts and, where this shell would not run it, what to change ([DesktopAct.Done.said]
     *  empty where nothing here links it), or refused with nothing changed and what to do. */
    fun link(path: String?): DesktopAct {
        val head = wrap() ?: return DesktopAct.Done("")
        val caller = path?.let(::CallerPath)
        val linked = head.command()?.let { cmd -> already(head, cmd, caller) } ?: wrapped(head, caller)
        val unreached = head.command()?.let { cmd -> caller?.passesOver(cmd) }
        return if (linked is DesktopAct.Done && unreached != null) {
            linked.copy(said = "${linked.said}; $unreached")
        } else {
            linked
        }
    }

    /** [said], with what linking `claude` did, for a move that has no shell's PATH to go by. */
    fun linked(said: String): String = when (val linked = link(null)) {
        is DesktopAct.Done -> listOf(said, linked.said).filter(String::isNotEmpty).joinToString("; ")
        is DesktopAct.Refused -> "$said; ${linked.reason}, so it runs as before"
    }

    private fun wrapped(head: WrappedHead, caller: CallerPath?): DesktopAct =
        when (val result = head.wrap(caller)) {
            is WrapResult.Ok -> DesktopAct.Done(
                "`claude` at ${head.command()} is linked to splice now, and starts Claude Code at " +
                    result.status.realBinaryPath,
            )
            is WrapResult.Refused ->
                DesktopAct.Refused(HttpStatus.CONFLICT, "`claude` is not linked to splice: ${result.reason}")
        }

    private fun already(head: WrappedHead, cmd: Path, caller: CallerPath?): DesktopAct =
        when (val chosen = head.claude(caller)) {
            is ClaudeToRun.Lost -> DesktopAct.Refused(HttpStatus.CONFLICT, chosen.reason)
            is ClaudeToRun.Wrapped ->
                DesktopAct.Done("`claude` at $cmd is splice's, and starts Claude Code at ${chosen.path}")
            ClaudeToRun.ThroughPath -> DesktopAct.Done("claude runs directly")
        }
}
