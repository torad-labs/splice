package splice.app.gym

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal fun interface GymWrite {
    suspend operator fun invoke(line: ByteArray)

    suspend fun finish() = Unit
}

/** The writer is the only consumer. Queue operations share the episode's ordering lock; I/O never holds it. */
internal class GymDelivery(private val episode: GymEpisode, private val capacity: Int) {
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private val queue = ArrayDeque<GymTicket>()
    private var writing: CompletableDeferred<Unit>? = null
    private var writer: Job? = null
    private var disconnected = false

    // Reserve the teardown fence before the HTTP engine can start framing the response.
    fun subscribe(): Deferred<Unit>? {
        if (writing != null) return null
        return CompletableDeferred<Unit>().also { writing = it }
    }

    // A failed response may never enter writeTo. In that case no later pump may touch the channel.
    fun responseEnded() {
        synchronized(episode) {
            if (writer == null) writing?.complete(Unit)
        }
    }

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
        disconnected = true
        queue.clear()
        ready.close()
        writer?.cancel()
        return writing
    }

    // Cancel only the body writer, not the engine's response job or the control request.
    suspend fun pump(write: GymWrite) = coroutineScope {
        launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            synchronized(episode) {
                if (checkNotNull(writing).isCompleted) return@launch
                writer = job
                if (disconnected) job.cancel()
            }
            send(write)
        }.join()
    }

    private suspend fun send(write: GymWrite) {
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
                synchronized(episode) {
                    writer = null
                    writing?.complete(Unit)
                }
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
            currentCoroutineContext().ensureActive()
            write(bytes)
        }
    }
}
