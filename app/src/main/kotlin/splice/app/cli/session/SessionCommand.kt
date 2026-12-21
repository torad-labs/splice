// NEW: `splice session <list|read|screen|stop|resume>`: Splice-managed session inspection and lifecycle backed by seatd.
package splice.app.cli.session

import splice.app.cli.accounts.AvailabilitySource
import splice.app.cli.accounts.DaemonAvailabilitySource
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText
import splice.sessions.peerhost.SEATD_JSON_FLAG

internal const val SESSION_USAGE: String =
    "list [--json] | read|screen <name> [--since <hash>] [--capture] [--json] | " +
        "stop <name> [--json] | resume <name> [--session <id>] [--attach] [--json]"

/** Inspects and controls seatd-backed Splice sessions without exposing raw `seatd` invocations. */
internal class SessionCommand(
    private val env: EnvReader = EnvReader(System::getenv),
    private val out: TerminalOutput = TerminalOutput(::println),
    private val err: TerminalOutput = TerminalOutput(System.err::println),
    private val seatd: SeatdCli = SeatdCli(DefaultSeatdLocator(env)),
    private val peers: SessionPeerBridge = ControlPlanePeerBridge(env),
    private val availability: AvailabilitySource = DaemonAvailabilitySource(env),
    private val times: LocalTimeText = LocalTimeText(),
) {
    private val readResume = SessionReadResume(seatd, peers, out, err)

    fun run(args: List<String>): Int {
        val verb = args.firstOrNull().orEmpty()
        val rest = args.drop(1)
        val code = when (verb) {
            "list" -> list(rest)
            "read", "screen" -> readResume.read(rest)
            "stop" -> stop(rest)
            "resume" -> readResume.resume(rest)
            else -> null
        }
        if (code == null) err.line("usage: splice session $SESSION_USAGE")
        return code ?: 2
    }

    private fun list(args: List<String>): Int? {
        val parsed = SessionFlagParser(emptySet(), setOf(SEATD_JSON_FLAG)).parse(args) ?: return null
        if (parsed.words.isNotEmpty()) return null
        val jsonOut = SEATD_JSON_FLAG in parsed.switches
        return when (val reply = seatd.list()) {
            SeatdReply.MissingBinary -> missingSeatd()
            is SeatdReply.Failed -> failed(reply)
            is SeatdReply.Ok -> {
                val rows = SessionFormatting.parseList(reply.result)
                val liveAvailability = availability.read()
                if (jsonOut) {
                    out.line(SessionFormatting.formatListJson(rows, liveAvailability))
                } else {
                    SessionFormatting.formatListText(rows, liveAvailability, times).forEach(out::line)
                }
                0
            }
        }
    }

    private fun stop(args: List<String>): Int? {
        val parsed = SessionFlagParser(emptySet(), setOf(SEATD_JSON_FLAG)).parse(args) ?: return null
        val name = parsed.words.singleOrNull() ?: return null
        val jsonOut = SEATD_JSON_FLAG in parsed.switches
        return when (val reply = seatd.stop(name)) {
            SeatdReply.MissingBinary -> missingSeatd()
            is SeatdReply.Failed -> failed(reply)
            is SeatdReply.Ok -> {
                emitStop(name, peers.revoke(name), jsonOut)
                0
            }
        }
    }

    private fun emitStop(name: String, peer: PeerBridgeOutcome, jsonOut: Boolean) {
        if (jsonOut) {
            out.line(SessionFormatting.formatStopJson(name, peer))
            return
        }
        when (peer) {
            PeerBridgeOutcome.Ok -> out.line("stopped $name (peer revoked)")
            PeerBridgeOutcome.NotPresent -> out.line("stopped $name")
            is PeerBridgeOutcome.Skipped -> {
                out.line("stopped $name")
                err.line("splice session: peer revoke skipped (${peer.reason})")
            }
        }
    }

    private fun missingSeatd(): Int {
        err.line("splice session: $SEATD_MISSING_MESSAGE")
        return 1
    }

    private fun failed(reply: SeatdReply.Failed): Int {
        err.line("splice session: ${reply.reason}")
        return if (reply.exitCode == 0) 1 else reply.exitCode
    }
}
