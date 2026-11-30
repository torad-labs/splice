package splice.server.caller

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import splice.core.listen.IpLiterals
import splice.core.topology.PersonEmails
import splice.core.topology.ServerConfig
import splice.core.topology.identity.ServerOwnerIds

internal class AdminAccess(
    server: ServerConfig,
    private val addresses: ClientAddresses,
) {
    private val ranges = server.adminCidrs.map { requireNotNull(IpLiterals.prefix(it)) }

    private val admins = server.admins.mapNotNull(ServerOwnerIds::read).toSet()

    fun names(person: String): Boolean = person in admins

    fun allowsOwner(call: ApplicationCall, person: String): Boolean = names(person) && allowsAddress(call)

    /** Dashboard authorization is for email identities; it must not issue email headers for plain owner IDs. */
    fun allows(call: ApplicationCall, person: String): Boolean =
        PersonEmails.read(person) != null && allowsOwner(call, person)

    fun allowsAddress(call: ApplicationCall): Boolean {
        if (ranges.isEmpty()) return true
        val forwarded = call.request.headers.getAll(HttpHeaders.XForwardedFor)?.joinToString(",")
        val client = addresses.verified(call.request.origin.remoteAddress, forwarded)?.let(IpLiterals::parse)
            ?: return false
        return ranges.any { it.holds(client) }
    }
}
