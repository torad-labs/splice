// NEW: peers on another machine (docs/peers.md, "Message a session on another machine", Dec 21, 2026). What `splice
// peer send` from a shell or an unregistered session (no peer bound, no `--as`) does with a target on another machine.
//
// Jan 2, 2027: such a send went straight to that machine's share listener, as from `shell@<this machine>`, and
// `splice peer list --machine` read that listener's list. Share mode is removed, with the Tailscale CLI both asked,
// so the address is still read and the send is answered here as unavailable. A bound peer's send still goes to the
// daemon, which answers the same.
package splice.sessions.command.peer

import splice.core.terminal.TerminalOutput
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.daemonclient.command.VerbExit
import splice.share.client.NO_PEER_MACHINES
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.server.ShareMachine

/** `splice peer send <peer>@<machine>` with no peer bound. */
internal class PeerMachineVerbs(private val err: TerminalOutput) {
    private val destinations by lazy { PeerDestinations(ShareMachine(LogSink { }).name()) }

    /** Where [to] sends; a target with no `@` is local at once. */
    fun destination(to: String): PeerDestination = if ('@' !in to) PeerDestination.Here(to) else destinations.route(to)

    /** A message for [remote] that nothing carries: the reason on stderr, and the exit code of a 503. */
    fun unreached(remote: PeerDestination.Machine): Int {
        err.line("splice peer: ${remote.machine} $NO_PEER_MACHINES (${HttpStatus.SERVICE_UNAVAILABLE})")
        return VerbExit.refused(HttpStatus.SERVICE_UNAVAILABLE)
    }
}
