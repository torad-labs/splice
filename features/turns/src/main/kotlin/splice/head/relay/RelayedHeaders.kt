// NEW: gateway Responses. The headers a relayed request goes upstream with: the client's own that the provider says
// its upstream reads, then the provider's for the login, then the login's own. A later one replaces an earlier one of
// the same name, so nothing the client sends stands in for what the login must say.
package splice.head.relay

import io.ktor.server.application.ApplicationCall
import splice.core.auth.Credentials
import splice.upstream.CredentialHeaders
import splice.upstream.Provider
import splice.upstream.ResponsesRelay

internal class RelayedHeaders(
    private val provider: Provider,
    private val relay: ResponsesRelay,
    private val login: CredentialHeaders?,
) {
    /** [withheld] are the lowercase names of headers the gateway found carrying a key of its own, which never ride
     *  upstream whatever the provider says of their names. */
    suspend fun of(call: ApplicationCall, credentials: Credentials, withheld: Set<String>): Map<String, String> {
        val asked = call.request.headers
        val carried = asked.names()
            .filter { name -> relay.carries(name) && name.lowercase() !in withheld }
            .mapNotNull { name -> asked[name]?.let { name.lowercase() to it } }
            .toMap()
        val own = provider.extraHeaders(credentials) + login?.invoke(credentials).orEmpty()
        return carried.filterKeys { name -> own.keys.none { it.equals(name, ignoreCase = true) } } + own
    }
}
