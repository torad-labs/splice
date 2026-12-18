package splice.app.gym.supervisor

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.gym.protocol.HandoffInbound
import splice.app.gym.protocol.HandoffWire
import splice.daemonclient.http.GymControlClient
import splice.daemonclient.http.GymEnrollIdentity
import splice.daemonclient.http.GymEnrollReceipt
import splice.daemonclient.http.GymEnrollReply
import splice.daemonclient.http.GymStreamOpenReply
import splice.lifecycle.gym.GymChildExit
import splice.lifecycle.gym.GymPacketRecvResult

// why: a peer that stopped reading can also block a native send; shutdown releases it.
private const val WAKE_GRACE_MS = 2_000L

internal class GymSupervisorRun(
    private val client: GymControlClient,
    private val enrollment: GymSupervisorEnrollment,
    private val io: GymRunIo,
    private val readers: CoroutineDispatcher,
) {
    suspend fun run(): GymSupervisorResult = coroutineScope {
        val episodes = GymEpisodeTracker(this, client, io, readers)
        val packets = launch { receive(episodes) }
        var drained = false
        val exit: GymChildExit
        try {
            io.awaitUnlessAborted(packets)
            if (!io.aborted) episodes.drain()
            drained = !io.aborted
        } finally {
            exit = withContext(NonCancellable) {
                if (!drained) {
                    io.abort("supervision_cancelled")
                    if (withTimeoutOrNull(WAKE_GRACE_MS) { packets.join() } == null) io.child.closeSocket()
                    packets.join()
                    episodes.withdraw()
                }
                io.reap()
            }
        }
        episodes.result(exit)
    }

    private suspend fun receive(episodes: GymEpisodeTracker) {
        while (!io.aborted) {
            val packet = io.child.recvPacket()
            if (io.aborted || packet == GymPacketRecvResult.Eof) break
            handle(packet, episodes)
        }
        if (episodes.hasOpen()) io.abort("child_closed_with_active_episodes")
    }

    private suspend fun handle(packet: GymPacketRecvResult, episodes: GymEpisodeTracker) {
        when (packet) {
            is GymPacketRecvResult.Packet -> dispatch(io.spoke(HandoffWire.decode(packet.bytes)), episodes)
            GymPacketRecvResult.Eof, GymPacketRecvResult.Woken -> Unit
            GymPacketRecvResult.Truncated -> io.abort("truncated_packet")
            GymPacketRecvResult.AncillaryRejected -> io.abort("unexpected_ancillary")
            is GymPacketRecvResult.Failed -> io.abort("receive_failed")
        }
    }

    private suspend fun dispatch(packet: HandoffInbound, episodes: GymEpisodeTracker) {
        when (packet) {
            is HandoffInbound.Ready -> ready(packet, episodes)
            is HandoffInbound.Finished -> episodes.finished(packet)
            is HandoffInbound.Invalid -> io.abort(packet.reason)
        }
    }

    private suspend fun ready(packet: HandoffInbound.Ready, episodes: GymEpisodeTracker) {
        val request = enrollment.admit(packet) ?: return io.abort("out_of_scope_ready")
        val receipt = when (val reply = client.enroll(request)) {
            is GymEnrollReply.Enrolled -> reply.receipt
            is GymEnrollReply.Conflict -> return io.abort("binding_unavailable")
            is GymEnrollReply.Malformed, is GymEnrollReply.NotConnected,
            is GymEnrollReply.Rejected, is GymEnrollReply.Uncertain,
            -> return io.abort("enrollment_failed")
        }
        val refusal = enrollment.refusal(request.identity, receipt)
        if (refusal != null) {
            io.abort(refusal)
            if (refusal == "producer_epoch_changed") episodes.revoke(receipt.episodeId)
        } else {
            openStream(request.identity, receipt, episodes)
        }
    }

    private suspend fun openStream(
        identity: GymEnrollIdentity,
        receipt: GymEnrollReceipt,
        episodes: GymEpisodeTracker,
    ) {
        when (val opened = client.openStream(receipt.episodeId)) {
            is GymStreamOpenReply.Opened -> {
                episodes.open(receipt, opened.stream)
                if (!io.aborted) io.send(enrollment.frame(identity, receipt))
            }
            is GymStreamOpenReply.TransportFailure, is GymStreamOpenReply.Unavailable -> {
                io.abort("stream_open_failed")
                episodes.revoke(receipt.episodeId)
            }
        }
    }
}
