package splice.app.gym

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel

internal fun interface GymWrite {
    suspend operator fun invoke(line: ByteArray)

    suspend fun finish() = Unit
}

/** The writer is the only consumer. Queue operations share the episode's ordering lock; I/O never holds it. */
internal class GymDelivery(private val episode: GymEpisode, private val capacity: Int) {
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private val queue = ArrayDeque<GymTicket>()
    private var writing: CompletableDeferred<Unit>? = null
    private var disconnected = false

    fun offer(ticket: GymTicket): Boolean {
        if (queue.size >= capacity || disconnected) return false
        queue.addLast(ticket)
        signal()
        return true
    }

    fun signal() {
        ready.trySend(Unit)
    }

    fun take(): GymTicket? = queue.removeFirstOrNull()

    fun revoke(): Deferred<Unit>? {
        queue.clear()
        ready.close()
        return writing
    }

    suspend fun pump(write: GymWrite) {
        val drained = CompletableDeferred<Unit>()
        synchronized(episode) { writing = drained }
        try {
            while (ready.receiveCatching().isSuccess) {
                if (drain(write)) return
            }
        } finally {
            synchronized(episode) {
                disconnected = true
                queue.clear()
            }
            // A successful flush is not the writer's last possible I/O. Fence teardown as well.
            try {
                write.finish()
            } finally {
                drained.complete(Unit)
            }
        }
    }

    private suspend fun drain(write: GymWrite): Boolean {
        var ticket = episode.release()
        while (ticket != null) {
            deliver(ticket, write)
            if (ticket.fact is GymFact.Seal) return true
            ticket = episode.release()
        }
        return false
    }

    private suspend fun deliver(ticket: GymTicket, write: GymWrite) {
        val bytes = ticket.line(episode.stream)
        if (bytes == null) {
            episode.projectionFailed()
        } else {
            write(bytes)
        }
    }
}
