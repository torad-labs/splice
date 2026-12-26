// PORT-OF: WsUpstream.kt @ 81ff23c — invariants: a failed connect logs and returns null (SSE
// fallback) without ever registering a connection; a fresh generation is minted only once a socket
// is actually attempted.
package splice.dialect.responses.websocket

import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import splice.core.client.LocalLaunchHeaders
import splice.core.util.Cancellables
import splice.core.util.ERR_SNIPPET
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// Bounded so a stalled consumer cannot buffer unboundedly; the turn watchdog fires long
// before a healthy translator falls 1024 events behind. Overflow = kill (InboxListener).
private const val INBOX_CAPACITY = 1024

/** Opens ONE upstream socket for a key: mint its generation, wire the inbox and its listener, and
 *  call the connector. The registry (per-key sockets, the sweep) is
 *  [WsConnectionPool]'s job — this is only ever the socket-opening half of "connect". */
internal class WsConnectionFactory(
    private val connector: WsConnector,
    private val log: LogSink,
    private val logKeys: WsLogKeys,
    private val openSockets: OpenSockets,
    private val clock: ElapsedClock,
) {
    private val generations = AtomicLong(0)

    internal suspend fun connect(
        key: String,
        session: String?,
        headers: Map<String, String>,
        wssUrl: String,
    ): WsConnection? {
        val label = logKeys.logKey(key) + (session?.let { " session=$it" } ?: "")
        val generation = generations.incrementAndGet()
        val inbox = Channel<JsonObject>(INBOX_CAPACITY)
        val holder = AtomicReference<WsConnection?>(null)
        val anomalyObserved = AtomicBoolean(false)
        // Born with the socket, before the listener: the first server ping can land during the
        // handshake, and a close line must be able to name the socket that never got registered.
        val pulse = WsPulse(label, openSockets, clock)
        val listener = InboxListener(
            inbox,
            log,
            terminalSeen = { holder.get()?.terminalSeen?.get() == true },
            pulse = pulse,
        ) {
            // A connector may synchronously deliver callbacks before it returns the socket. Set the
            // latch FIRST, then try the owner: whichever side wins publication observes the anomaly.
            anomalyObserved.set(true)
            holder.get()?.kill()
        }
        val socket = Cancellables.runCatchingCancellable {
            connector(URI.create(wssUrl), headers.filterKeys { !LocalLaunchHeaders.privateHeader(it) }, listener)
        }.getOrElse { e ->
            log(
                "[ws] $label connect failed (${e::class.simpleName}: " +
                    "${e.message?.take(ERR_SNIPPET)}); the socket declines the round\n",
            )
            return null
        }
        val conn = WsConnection(socket, inbox, generation, log, pulse, label)
        holder.set(conn)
        if (anomalyObserved.get()) {
            conn.kill()
            log("[ws] $label handshake protocol anomaly; the socket declines the round\n")
            return null
        }
        return conn
    }
}
