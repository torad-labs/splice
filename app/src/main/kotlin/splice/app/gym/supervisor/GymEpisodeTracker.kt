package splice.app.gym.supervisor

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splice.app.gym.protocol.EvidenceEofVerdict
import splice.app.gym.protocol.HandoffEpisode
import splice.app.gym.protocol.HandoffInbound
import splice.app.gym.protocol.HandoffOutbound
import splice.daemonclient.http.GymControlClient
import splice.daemonclient.http.GymEnrollReceipt
import splice.daemonclient.http.GymEventStream
import splice.daemonclient.http.GymMutationReply
import splice.lifecycle.gym.GymChildExit

// why: a dead writer cannot hold the supervisor past a bounded drain after revocation.
private const val REVOKE_DRAIN_MS = 5_000L

private enum class Phase { OPEN, CLOSING, REVOKING }

private class ActiveEpisode(
    val episode: HandoffEpisode,
    val stream: GymEventStream,
    val reader: Deferred<EvidenceEofVerdict?>,
    var phase: Phase,
) {
    fun withdrawing(): Boolean {
        val open = phase == Phase.OPEN
        phase = Phase.REVOKING
        return open
    }
}

/** Only the packet loop adds episodes and starts closes. A close retires its entry only after verified EOF. */
internal class GymEpisodeTracker(
    private val jobs: CoroutineScope,
    private val client: GymControlClient,
    private val io: GymRunIo,
    private val readerDispatcher: CoroutineDispatcher,
) {
    private val active = mutableMapOf<String, ActiveEpisode>()
    private val closingJobs = mutableListOf<Job>()
    private val completed = mutableSetOf<String>()
    private val incomplete = mutableMapOf<String, String>()
    private val unsupported = mutableSetOf<String>()
    private val revoked = mutableSetOf<String>()

    suspend fun open(receipt: GymEnrollReceipt, stream: GymEventStream) {
        val episode = HandoffEpisode(receipt.runId, receipt.episodeId)
        val reader = jobs.async(readerDispatcher) { GymEvidenceReader(io, receipt).drain(stream) }
        val phase = if (receipt.supported) Phase.OPEN else Phase.CLOSING
        val entry = ActiveEpisode(episode, stream, reader, phase)
        synchronized(active) { active[receipt.episodeId] = entry }
        // Even an unsupported probe seals only on POST close, not on subscribe.
        if (!receipt.supported) io.awaitUnlessAborted(close(entry))
    }

    fun finished(packet: HandoffInbound.Finished) {
        val entry = synchronized(active) {
            active[packet.episodeId]?.takeIf { it.episode.runId == packet.runId && it.phase == Phase.OPEN }
                ?.also { it.phase = Phase.CLOSING }
        }
        if (entry == null) io.abort("unexpected_finished") else close(entry)
    }

    fun hasOpen(): Boolean = synchronized(active) { active.values.any { it.phase == Phase.OPEN } }

    private fun close(entry: ActiveEpisode): Job {
        val job = jobs.launch {
            val id = entry.episode.episodeId
            if (client.closeEpisode(id) != GymMutationReply.Ok(id, "closed")) {
                io.abort("close_failed")
            } else {
                val verdict = entry.reader.await()
                if (verdict != null) retire(entry, verdict)
            }
        }
        closingJobs.add(job)
        return job
    }

    private fun retire(entry: ActiveEpisode, verdict: EvidenceEofVerdict) {
        val id = entry.episode.episodeId
        synchronized(active) {
            if (entry.phase == Phase.REVOKING) return
            when (verdict) {
                EvidenceEofVerdict.Complete -> completed.add(id)
                EvidenceEofVerdict.Unsupported -> unsupported.add(id)
                is EvidenceEofVerdict.Incomplete -> incomplete[id] = verdict.coverage
                is EvidenceEofVerdict.Failed, EvidenceEofVerdict.MissingTerminal -> return
            }
            active.remove(id)
        }
    }

    suspend fun drain() {
        for (job in closingJobs) {
            if (io.aborted) break
            io.awaitUnlessAborted(job)
        }
    }

    suspend fun withdraw() = coroutineScope {
        val (pending, open) = synchronized(active) {
            val entries = active.values.toList()
            entries to entries.filter { it.withdrawing() }
        }
        val cancels = launch { open.forEach { io.send(HandoffOutbound.Cancel(it.episode)) } }
        val fences = pending.map { entry -> launch { revoke(entry.episode.episodeId) } }
        if (withTimeoutOrNull(REVOKE_DRAIN_MS) { cancels.join() } == null) io.child.closeSocket()
        fences.joinAll()
        val readers = pending.map { it.reader }
        if (withTimeoutOrNull(REVOKE_DRAIN_MS) { readers.joinAll() } == null) {
            pending.forEach { it.stream.close() }
            readers.joinAll()
        }
        closingJobs.joinAll()
    }

    fun revoke(episodeId: String) {
        if (client.revokeEpisode(episodeId) == GymMutationReply.Ok(episodeId, "revoked")) {
            synchronized(active) { revoked.add(episodeId) }
        }
    }

    fun result(exit: GymChildExit): GymSupervisorResult =
        GymSupervisorResult(io.abortReason, exit, completed, unsupported, incomplete, revoked)
}
