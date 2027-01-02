// NEW: whether each gateway this machine joined answers now and still takes the key kept for it. `splice join`,
// `splice status` and `splice doctor` all read it here, so a gateway that is off or a key it no longer takes is said in
// the same words by each.
package splice.share.server

import splice.core.server.JoinedGatewayReading
import splice.core.server.RemoteAnswer
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.upstream.codemode.ProcessDispatchers

public class JoinedGateways(env: EnvReader) {
    private val logins = LaptopLogins(env).logins
    private val profiles = ServerProfiles(ProcessDispatchers().io())

    /** Every gateway [topology] joins, asked now, in splice.toml's order. */
    public fun readings(topology: Topology): List<JoinedGatewayReading> = topology.join.map { (name, join) ->
        when (val read = profile(join.url)) {
            is RemoteAnswer.Had -> JoinedGatewayReading(name, join.url, read.value, refusal = null)
            is RemoteAnswer.Refused -> JoinedGatewayReading(name, join.url, person = null, refusal = read.why)
        }
    }

    /** Whose key the gateway at [url] takes from this machine. */
    private fun profile(url: String): RemoteAnswer<String> {
        val origin = logins.origin(url) ?: return RemoteAnswer.Refused("$url is not a gateway's address")
        val key = logins.of(origin)
            ?: return RemoteAnswer.Refused("this machine holds no key for $origin; join it again with a new one")
        return profiles.readNow(origin, key).then { RemoteAnswer.Had(it.key.person) }
    }
}
