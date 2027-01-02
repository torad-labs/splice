// NEW: peers through the gateway. The keyed listener opens before the control plane builds the peer routes, so it
// reaches them through here: each request reads the control plane's current peer routes, waiting out its start once,
// and is answered unavailable, with nothing dispatched, while there are none.
package splice.app.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.server.GatewayPeerAnswer
import splice.core.server.GatewayPeerStream
import splice.core.server.GatewayPeers
import splice.core.wire.HttpStatus

/** The control plane's peer routes for the keyed listener, as they stand when asked; null while it has none. */
internal fun interface GatewayPeersSource {
    suspend operator fun invoke(): GatewayPeers?
}

/** The peer routes [source] holds now, asked at each request. */
internal class GatewayPeersWhenUp(private val source: GatewayPeersSource) : GatewayPeers {
    override suspend fun list(device: String): GatewayPeerAnswer = source()?.list(device) ?: notUp()

    override suspend fun send(device: String, body: JsonObject?): GatewayPeerAnswer =
        source()?.send(device, body) ?: notUp()

    override suspend fun publish(device: String, body: JsonObject?): GatewayPeerAnswer =
        source()?.publish(device, body) ?: notUp()

    override suspend fun outcome(device: String, body: JsonObject?): GatewayPeerAnswer =
        source()?.outcome(device, body) ?: notUp()

    override suspend fun open(device: String): GatewayPeerStream? = source()?.open(device)

    override suspend fun keep(devices: Set<String>) {
        source()?.keep(devices)
    }

    private fun notUp(): GatewayPeerAnswer {
        val reason = "Peer routes did not open on the gateway. No message was dispatched. Check splice status there."
        return GatewayPeerAnswer(
            HttpStatus.SERVICE_UNAVAILABLE,
            buildJsonObject {
                put("status", "unavailable")
                put("reason", reason)
                put("error", reason)
            },
        )
    }
}
