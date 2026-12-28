package splice.head.wire.direct

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.head.wire.FrameWrite
import splice.head.wire.HEARTBEAT_EVERY_TICKS
import splice.head.wire.NATIVE_CLIENT_PING_MS
import splice.head.wire.PING_FRAME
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
    private var started = false
    private var active = false

    fun open() = send(SseFraming.PING_COMMENT)

    override suspend fun invoke(frame: String) {
        wire.withLock {
            send(frame)
            started = true
            active = true
        }
    }

    suspend fun keepAlive() {
        val interval = HEARTBEAT_EVERY_TICKS * NATIVE_CLIENT_PING_MS
        var quiet = 0L
        while (ticker.awaitTick(pingMs)) {
            try {
                wire.withLock {
                    if (active) {
                        quiet = 0L
                        active = false
                    } else {
                        quiet += pingMs
                        // A ping event is legal only after message_start.
                        if (started && quiet >= interval) {
                            send(PING_FRAME)
                            quiet = 0L
                        } else {
                            send(SseFraming.PING_COMMENT)
                        }
                    }
                }
            } catch (failure: IOException) {
                // A failed client write is terminal. Cancel the drive and let writeStream abandon this response.
                throw IOException("Desktop disconnected during a Gemini keepalive", failure)
            } catch (failure: IllegalStateException) {
                throw IllegalStateException("Desktop closed the Gemini stream during a keepalive", failure)
            }
        }
    }

    private fun send(frame: String) {
        out.write(frame)
        out.flush()
    }
}
