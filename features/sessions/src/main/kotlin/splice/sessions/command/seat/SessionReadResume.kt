// NEW: `splice session read|screen` and `splice session resume` handlers split from SessionCommand.
package splice.sessions.command.seat

import kotlinx.serialization.json.JsonObject
import splice.core.terminal.TerminalOutput
import splice.sessions.peerhost.SEATD_JSON_FLAG

internal class SessionReadResume(
    private val seatd: SeatdCli,
    private val peers: SessionPeerBridge,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
) {
    fun read(args: List<String>): Int? {
        val parsed = SessionFlagParser(setOf(FLAG_SINCE), setOf(FLAG_CAPTURE, SEATD_JSON_FLAG)).parse(args)
        val name = parsed?.words?.singleOrNull() ?: return null
        val since = parsed.values[FLAG_SINCE]
        val capture = FLAG_CAPTURE in parsed.switches
        val jsonOut = SEATD_JSON_FLAG in parsed.switches
        return if (capture && since != null) {
            err.line("splice session: $FLAG_SINCE cannot be combined with $FLAG_CAPTURE")
            2
        } else {
            runRead(name, since, capture, jsonOut)
        }
    }

    fun resume(args: List<String>): Int? {
        val parsed = SessionFlagParser(setOf(FLAG_SESSION), setOf(FLAG_ATTACH, SEATD_JSON_FLAG)).parse(args)
        val name = parsed?.words?.singleOrNull() ?: return null
        val sessionId = parsed.values[FLAG_SESSION]
        val attach = FLAG_ATTACH in parsed.switches
        val jsonOut = SEATD_JSON_FLAG in parsed.switches
        return if (attach && jsonOut) {
            err.line("splice session: $SEATD_JSON_FLAG cannot be combined with $FLAG_ATTACH")
            2
        } else {
            runResume(name, sessionId, attach, jsonOut)
        }
    }

    private fun runRead(name: String, since: String?, capture: Boolean, jsonOut: Boolean): Int =
        when (val statusReply = seatd.status(name)) {
            SeatdReply.MissingBinary -> missingSeatd()
            is SeatdReply.Failed -> failed(statusReply)
            is SeatdReply.Ok -> {
                val screenReply = if (capture) seatd.capture(name) else seatd.readScreen(name, since)
                when (screenReply) {
                    SeatdReply.MissingBinary -> missingSeatd()
                    is SeatdReply.Failed -> failed(screenReply)
                    is SeatdReply.Ok -> {
                        val snapshot = SessionFormatting.parseRead(
                            name,
                            statusReply.result,
                            screenReply.result,
                            capture,
                        )
                        emitRead(snapshot, jsonOut)
                        0
                    }
                }
            }
        }

    private fun emitRead(snapshot: SessionReadSnapshot, jsonOut: Boolean) {
        if (jsonOut) {
            out.line(SessionFormatting.formatReadJson(snapshot))
            return
        }
        out.line(SessionFormatting.formatReadHeader(snapshot))
        if (snapshot.unchanged) {
            out.line("(unchanged)")
        } else if (!snapshot.screen.isNullOrEmpty()) {
            out.line(snapshot.screen.trimEnd('\n'))
        }
    }

    private fun runResume(name: String, sessionId: String?, attach: Boolean, jsonOut: Boolean): Int =
        when (val reply = seatd.resume(name, sessionId)) {
            SeatdReply.MissingBinary -> missingSeatd()
            is SeatdReply.Failed -> failed(reply)
            is SeatdReply.Ok -> {
                if (attach) {
                    attachResumed(name)
                } else {
                    emitResume(name, reply.result, peers.lookup(name), jsonOut)
                    0
                }
            }
        }

    private fun attachResumed(name: String): Int = when (val attached = seatd.attach(name)) {
        SeatdReply.MissingBinary -> missingSeatd()
        is SeatdReply.Failed -> failed(attached)
        is SeatdReply.Ok -> 0
    }

    private fun emitResume(name: String, result: JsonObject?, peer: PeerLookupOutcome, jsonOut: Boolean) {
        if (jsonOut) {
            out.line(SessionFormatting.formatResumeJson(name, result, peer))
            return
        }
        val peerNote = when (peer) {
            is PeerLookupOutcome.Attached -> " (peer attached)"
            PeerLookupOutcome.Pending -> " (peer attaching)"
            is PeerLookupOutcome.Unavailable -> ""
        }
        out.line("resumed $name$peerNote")
        if (peer is PeerLookupOutcome.Unavailable) {
            err.line("splice session: peer status unavailable (${peer.reason})")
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

private const val FLAG_SINCE = "--since"
private const val FLAG_CAPTURE = "--capture"
private const val FLAG_SESSION = "--session"
private const val FLAG_ATTACH = "--attach"
