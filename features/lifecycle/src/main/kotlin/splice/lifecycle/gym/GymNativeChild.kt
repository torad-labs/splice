package splice.lifecycle.gym

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Owns the socket, wake event and waitpid rights. close() kills and reaps a still-running child.
 * For graceful shutdown signal the child or closeSocket(), then waitExit() before leaving use. */
public interface GymNativeChild : AutoCloseable {
    public val pid: Long
    public fun sendPacket(data: ByteArray): GymPacketSendResult
    public fun recvPacket(): GymPacketRecvResult
    public fun wake(): Boolean
    public fun closeSocket()
    public fun signalTerm(): Boolean
    public fun signalKill(): Boolean
    public fun tryWaitExit(): GymChildExit

    /** Zero polls, positive waits up to that many milliseconds, negative waits until exit. */
    public fun waitExit(timeoutMs: Long = -1): GymChildExit
}

public sealed class GymPacketSendResult {
    public data object Sent : GymPacketSendResult()
    public data object PeerClosed : GymPacketSendResult()
    public data class Failed(public val errno: Int) : GymPacketSendResult()
}

public sealed class GymPacketRecvResult {
    public class Packet(public val bytes: ByteArray) : GymPacketRecvResult() {
        override fun toString(): String = "Gym packet (${bytes.size} bytes)"
    }
    public data object Eof : GymPacketRecvResult()
    public data object Woken : GymPacketRecvResult()
    public data object Truncated : GymPacketRecvResult()
    public data object AncillaryRejected : GymPacketRecvResult()
    public data class Failed(public val errno: Int) : GymPacketRecvResult()
}

public sealed class GymChildExit {
    public data object Running : GymChildExit()
    public data class Exited(public val code: Int) : GymChildExit()
    public data class Signaled(public val signal: Int) : GymChildExit()
    public data class Failed(public val errno: Int) : GymChildExit()
}

internal class LinuxGymChild(
    override val pid: Long,
    private val socket: Int,
    private val wakeFd: Int,
) : GymNativeChild {
    private val reader = Any()
    private val writer = Any()
    private val process = GymProcess(pid)

    @Volatile
    private var closed = false

    override fun sendPacket(data: ByteArray): GymPacketSendResult = synchronized(writer) {
        if (closed) return GymPacketSendResult.PeerClosed
        when (val rc = GymPosixNative.sendPacket(socket, data, data.size)) {
            0 -> GymPacketSendResult.Sent
            1 -> GymPacketSendResult.PeerClosed
            else -> GymPacketSendResult.Failed(-rc)
        }
    }

    override fun recvPacket(): GymPacketRecvResult = synchronized(reader) {
        if (closed) return GymPacketRecvResult.Eof
        val bytes = ByteArray(PACKET_LIMIT)
        when (val n = GymPosixNative.recvPacket(socket, wakeFd, bytes, bytes.size)) {
            0 -> GymPacketRecvResult.Eof
            WOKEN -> GymPacketRecvResult.Woken
            RECV_TRUNCATED -> GymPacketRecvResult.Truncated
            ANCILLARY_REJECTED -> GymPacketRecvResult.AncillaryRejected
            in 1..PACKET_LIMIT -> GymPacketRecvResult.Packet(bytes.copyOf(n))
            else -> GymPacketRecvResult.Failed(-n - RECV_ERRNO_BASE)
        }
    }

    @Synchronized
    override fun wake(): Boolean = !closed && GymPosixNative.wakeEventFd(wakeFd) == 0

    @Synchronized
    override fun closeSocket() {
        if (closed) return
        closed = true
        // Unblock both directions before waiting for in-flight operations. Neither descriptor can
        // be recycled under poll, recvmsg, send or a racing wake.
        GymPosixNative.shutdownSocket(socket)
        synchronized(reader) {
            synchronized(writer) {
                GymPosixNative.closeFd(socket)
                GymPosixNative.closeFd(wakeFd)
            }
        }
    }

    override fun signalTerm(): Boolean = process.signal(SIGTERM)
    override fun signalKill(): Boolean = process.signal(SIGKILL)
    override fun tryWaitExit(): GymChildExit = waitExit(0)
    override fun waitExit(timeoutMs: Long): GymChildExit = process.await(timeoutMs)

    override fun close() {
        closeSocket()
        process.reap()
    }
}

// Serialize waitpid and kill: after a successful reap the numeric pid can immediately name someone else.
// Yield the fair lock between bounded waits so another thread can signal even during an indefinite wait.
private class GymProcess(private val pid: Long) {
    private val lock = ReentrantLock(true)
    private var terminal: GymChildExit? = null

    fun signal(sig: Int): Boolean = lock.withLock {
        terminal == null && GymPosixNative.signalChild(pid, sig) == 0
    }

    fun await(timeoutMs: Long): GymChildExit {
        val start = System.nanoTime()
        var remaining = timeoutMs
        do {
            val slice = if (timeoutMs < 0) WAIT_SLICE_MS else minOf(remaining, WAIT_SLICE_MS)
            val status = lock.withLock { waitLocked(slice) }
            if (status != GymChildExit.Running) return status
            if (timeoutMs >= 0) remaining = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        } while (timeoutMs < 0 || remaining > 0)
        return GymChildExit.Running
    }

    fun reap() {
        lock.withLock {
            if (waitLocked(0) == GymChildExit.Running) {
                GymPosixNative.signalChild(pid, SIGKILL)
                waitLocked(-1)
            }
        }
    }

    private fun waitLocked(timeoutMs: Long): GymChildExit {
        terminal?.let { return it }
        val rc = GymPosixNative.waitChild(pid, timeoutMs)
        val status = when {
            rc < 0 -> GymChildExit.Failed(-rc)
            rc == 0 -> GymChildExit.Running
            rc and STATUS_MASK == 1 -> GymChildExit.Exited(rc shr STATUS_BITS)
            else -> GymChildExit.Signaled(rc shr STATUS_BITS)
        }
        if (status != GymChildExit.Running) terminal = status
        return status
    }
}

// why: Gym's maximum wire record; the JNI side independently enforces this limit.
private const val PACKET_LIMIT = 16_384

// why: JNI sentinel for an eventfd wake, separate from EOF and errors.
private const val WOKEN = -2

// why: JNI sentinel for MSG_TRUNC.
private const val RECV_TRUNCATED = -3

// why: JNI sentinel for ancillary data or MSG_CTRUNC.
private const val ANCILLARY_REJECTED = -4

// why: JNI offsets negative receive errnos to reserve distinct protocol outcomes.
private const val RECV_ERRNO_BASE = 1000

// why: Linux termination request on both supported architectures.
private const val SIGTERM = 15

// why: Linux forced termination on both supported architectures.
private const val SIGKILL = 9

// why: bound the time a waiter holds the process lock against a concurrent signal.
private const val WAIT_SLICE_MS = 25L

// why: the JNI wait result packs its kind into the low byte.
private const val STATUS_MASK = 0xff

// why: the high byte carries the process exit code or terminating signal.
private const val STATUS_BITS = 8
