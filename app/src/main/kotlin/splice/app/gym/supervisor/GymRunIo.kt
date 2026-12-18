package splice.app.gym.supervisor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.app.gym.protocol.HANDOFF_SCHEMA
import splice.app.gym.protocol.HandoffInbound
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
    private val schema = AtomicReference<String?>()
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

    /** The child speaks one schema for its whole run: the first valid packet names it, and a later packet in
     *  another is invalid. Frames to the child are written in it. */
    fun spoke(packet: HandoffInbound): HandoffInbound {
        val said = when (packet) {
            is HandoffInbound.Ready -> packet.schema
            is HandoffInbound.Finished -> packet.schema
            is HandoffInbound.Invalid -> return packet
        }
        schema.compareAndSet(null, said)
        return if (schema.get() == said) packet else HandoffInbound.Invalid("schema_changed")
    }

    suspend fun send(frame: HandoffOutbound) {
        sender.withLock {
            val cancel = frame is HandoffOutbound.Cancel
            if (aborted && !cancel) return
            val bytes = HandoffWire.encode(frame, schema.get() ?: HANDOFF_SCHEMA)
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
