package splice.app.gym.supervisor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.app.gym.protocol.HandoffOutbound
import splice.app.gym.protocol.HandoffWire
import splice.lifecycle.gym.GymChildExit
import splice.lifecycle.gym.GymEvidenceFile
import splice.lifecycle.gym.GymFileWriteResult
import splice.lifecycle.gym.GymNativeChild
import splice.lifecycle.gym.GymPacketSendResult
import java.util.concurrent.atomic.AtomicReference

// why: allow a cooperative child two seconds to exit before a forced reap.
private const val TERM_GRACE_MS = 2_000L

/** Readers can stop the packet loop even when no more packets or closing receipts are coming. */
internal class GymRunIo(val child: GymNativeChild, private val file: GymEvidenceFile) {
    private val writer = Mutex()
    private val sender = Mutex()
    private val stopped = CompletableDeferred<Unit>()
    private val reason = AtomicReference<String?>()
    val abortReason: String? get() = reason.get()
    val aborted: Boolean get() = abortReason != null

    fun abort(code: String) {
        if (reason.compareAndSet(null, code)) {
            stopped.complete(Unit)
            child.wake()
        }
    }

    suspend fun awaitUnlessAborted(job: Job) {
        select<Unit> {
            stopped.onAwait { }
            job.onJoin { }
        }
    }

    suspend fun send(frame: HandoffOutbound) {
        sender.withLock {
            val cancel = frame is HandoffOutbound.Cancel
            if (aborted && !cancel) return
            val bytes = HandoffWire.encode(frame)
            if (bytes == null || child.sendPacket(bytes) != GymPacketSendResult.Sent) {
                abort("grant_send_failed")
            }
        }
    }

    suspend fun append(text: String) {
        writer.withLock {
            // GymEventStream strictly decodes UTF-8; writeLine restores just the LF, without reserializing JSON.
            if (!aborted && file.writeLine(text) != GymFileWriteResult.Success) abort("evidence_write_failed")
        }
    }

    fun reap(): GymChildExit {
        if (aborted) {
            child.signalTerm()
            if (child.waitExit(TERM_GRACE_MS) == GymChildExit.Running) child.signalKill()
        }
        child.closeSocket()
        val exit = child.waitExit(-1)
        if (file.sync() != GymFileWriteResult.Success) abort("evidence_sync_failed")
        return exit
    }
}
