package splice.head.wire.direct

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.head.wire.FrameWrite
import splice.head.wire.HEARTBEAT_EVERY_TICKS
import splice.head.wire.NATIVE_CLIENT_PING_MS
import splice.head.wire.TurnTerminal
import splice.http.SseFraming
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.io.IOException
import java.io.Writer

/** An ACP model can be silent through setup, tool work and quota backoff. Only the socket gets
 * these keepalives. The model, transcript and token counters never see them. */
internal class DirectClient(
    private val out: Writer,
    private val pingMs: Long,
    private val ticker: Ticker = ProcessTicker(),
) : FrameWrite {
    private val wire = Mutex()
    private var active = false

    fun open() = send(SseFraming.PING_COMMENT)

    override suspend fun invoke(frame: String) {
        wire.withLock {
            send(frame)
            active = true
        }
    }

    suspend fun keepAlive(emitter: TurnTerminal) {
        val interval = HEARTBEAT_EVERY_TICKS * NATIVE_CLIENT_PING_MS
        var quiet = 0L
        while (ticker.awaitTick(pingMs)) {
            try {
                val heartbeat = wire.withLock {
                    if (active) {
                        quiet = 0L
                        active = false
                        false
                    } else {
                        quiet += pingMs
                        if (quiet >= interval) {
                            quiet = 0L
                            true
                        } else {
                            send(SseFraming.PING_COMMENT)
                            false
                        }
                    }
                }
                // heartbeat writes through this same mutex. Never acquire it recursively.
                if (heartbeat) emitter.heartbeat()
            } catch (failure: IOException) {
                // A failed client write is terminal. Cancel the drive and let writeStream abandon this response.
                throw IOException("Desktop disconnected during a Gemini keepalive", failure)
            } catch (failure: IllegalStateException) {
                // A CancellationException is one too on the JVM: the turn ended and stopped this keepalive.
                throw failure as? CancellationException
                    ?: IllegalStateException("Desktop closed the Gemini stream during a keepalive", failure)
            }
        }
    }

    private fun send(frame: String) {
        out.write(frame)
        out.flush()
    }
}
