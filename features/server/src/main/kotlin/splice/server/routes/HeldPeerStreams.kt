// NEW: peers through the gateway. `GET /gateway/peers/stream`: the one connection a device holds to its gateway while
// its daemon is up, answered as server-sent events and never ended by this side while the device's key stays live.
// The device is here for as long as it holds it, and what is for its sessions arrives on it.
//
//   event: ready     once, as the stream opens: {"device": <the name on the key>}
//   event: message   one for each thing on its way to the device, a JSON object
//   : keepalive      every five seconds with nothing to say
//
// Each five seconds the key the stream was opened with is checked again, as the revocation feed checks its own: a key
// revoked while its device holds a stream ends that stream within those seconds. Every write is bounded, so a device
// that stopped reading loses its stream and does not hold a connection here. The listener ends every stream as it
// stops answering, before it waits for the answers in flight, so a stop or a handover never waits on one.
package splice.server.routes

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerStream
import splice.core.server.GatewayPeers
import splice.core.util.JsonWire
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.http.SseChannelResponse
import splice.http.SseFrameFormat
import splice.http.SseFraming
import splice.server.caller.KeyAdmission
import java.util.concurrent.ConcurrentHashMap

/** The streams the devices hold on this listener, each admitted again by [credentials] while it is held. */
internal class HeldPeerStreams(private val credentials: KeyAdmission, private val voice: RefusalVoice) {
    private val framing = SseFrameFormat()
    private val open = ConcurrentHashMap.newKeySet<GatewayPeerStream>()

    /** Holds [device]'s stream on [call] until the device hangs up, opens another, or loses its key. */
    suspend fun hold(call: ApplicationCall, routes: GatewayPeers, device: String) {
        val stream = routes.open(device)
            ?: return voice.refuse(call, HttpStatus.SERVICE_UNAVAILABLE, NOT_HELD)
        open.add(stream)
        try {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            // A proxy that buffers a response would hold every message back until its buffer filled.
            call.response.headers.append(PROXY_BUFFERING_HEADER, "no")
            call.respond(SseChannelResponse { out -> write(call, device, stream, out) })
        } finally {
            open.remove(stream)
            stream.close()
        }
    }

    /** Ends every stream held here. */
    fun end() {
        open.toList().forEach { it.close() }
    }

    private suspend fun write(call: ApplicationCall, device: String, stream: GatewayPeerStream, out: ByteWriteChannel) {
        frame(out, framing.event(READY_EVENT, JsonWire.string(buildJsonObject { put("device", device) })))
        while (true) {
            val received = withTimeoutOrNull(STREAM_HEARTBEAT_MS) { stream.frames.receiveCatching() }
            if (received?.isClosed == true || !admitted(call, device)) break
            val message = received?.getOrNull()
            val said = message?.let { framing.event(MESSAGE_EVENT, JsonWire.string(it)) }
            frame(out, said ?: SseFraming.KEEPALIVE_COMMENT)
        }
    }

    /** Whether the key [call] presented is still a live key of [device]. */
    private fun admitted(call: ApplicationCall, device: String): Boolean =
        credentials.verified(call)?.let { it.ownersDevice && it.device == device } == true

    private suspend fun frame(out: ByteWriteChannel, frame: String) {
        withTimeout(STREAM_WRITE_MS) {
            out.writeStringUtf8(frame)
            out.flush()
        }
    }
}

private const val READY_EVENT = "ready"
private const val MESSAGE_EVENT = "message"

// The header nginx reads to pass a response through as it is written.
private const val PROXY_BUFFERING_HEADER = "X-Accel-Buffering"

private const val NOT_HELD =
    "Peer routes did not open on the gateway, so it holds no stream now. Check splice status there."

// why: with nothing to say, the key is checked again and the idle connection kept open every five seconds, as the
// revocation feed does.
private const val STREAM_HEARTBEAT_MS = 5_000L

// why: a device that stops reading must not hold its place here while a frame waits to be taken.
private const val STREAM_WRITE_MS = 5_000L
