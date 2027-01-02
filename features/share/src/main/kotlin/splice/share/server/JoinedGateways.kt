// NEW: whether each gateway this machine joined answers now and still takes the key kept for it. `splice join`,
// `splice status` and `splice doctor` all read it here, so a gateway that is off or a key it no longer takes is said in
// the same words by each.
package splice.share.server

import kotlinx.coroutines.asExecutor
import splice.core.server.JoinedGatewayReading
import splice.core.server.RemoteAnswer
import splice.core.topology.Topology
import splice.upstream.codemode.ProcessDispatchers
import java.util.concurrent.CompletableFuture

public class JoinedGateways(private val logins: ServerLogins) {
    private val io = ProcessDispatchers().io()
    private val profiles = ServerProfiles(io)

    /** Every gateway [topology] joins, in splice.toml's order. They are asked side by side: a machine away from all
     *  of them waits as long as for one. */
    public fun readings(topology: Topology): List<JoinedGatewayReading> {
        val side = io.asExecutor()
        return topology.join.map { (name, join) -> CompletableFuture.supplyAsync({ reading(name, join.url) }, side) }
            .map { it.join() }
    }

    private fun reading(name: String, url: String): JoinedGatewayReading = when (val read = profile(url)) {
        is RemoteAnswer.Had -> JoinedGatewayReading(name, url, read.value, refusal = null)
        is RemoteAnswer.Refused -> JoinedGatewayReading(name, url, person = null, refusal = read.why)
    }

    /** Whose key the gateway at [url] takes from this machine. */
    private fun profile(url: String): RemoteAnswer<String> {
        val origin = logins.origin(url) ?: return RemoteAnswer.Refused("$url is not a gateway's address")
        val key = logins.of(origin)
            ?: return RemoteAnswer.Refused("this machine holds no key for $origin; join it again with a new one")
        return profiles.readNow(origin, key).then { RemoteAnswer.Had(it.key.person) }
    }
}
