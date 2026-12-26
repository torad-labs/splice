// NEW: sessions on the owner's machines, as if local (docs/specs/door-network.md, "7. Peers on the tailnet", decision of
// Dec 21, 2026; docs/peers.md, "Sessions on your other machines"). Which of this machine's owner's other machines there
// are to ask for sessions: Tailscale's own peer list, `tailscale status --json`, read for the peers that are online, not
// tagged, and logged in by the same Tailscale user as this machine, each by its MagicDNS short name and the tailnet
// addresses Tailscale holds for it. Another user's node shared into the tailnet, a tagged node and an offline one are
// never asked, which is the same rule the share listener's TailnetOwnerCheck answers by on the other side.
package splice.share.client

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.listen.IpLiterals
import splice.core.util.JsonScalars
import splice.share.server.MACHINE_NAME_PATTERN
import splice.share.server.NO_USER
import splice.share.server.RUNNING
import splice.share.server.TailscaleCommand
import splice.share.server.TailscaleReply
import java.net.InetAddress

/** One other machine of this machine's owner: its MagicDNS short [name] and the tailnet [addresses] it holds. */
public data class TailnetMachine(val name: String, val addresses: List<InetAddress>)

/** This machine's owner's other machines that are on the tailnet now. Blocking; empty when Tailscale cannot say. */
public fun interface TailnetMachines {
    public fun owned(): List<TailnetMachine>
}

/** The real list: Tailscale's own status, read once per call. */
public class TailscaleMachines(private val command: TailscaleCommand) : TailnetMachines {
    private val machineName = Regex(MACHINE_NAME_PATTERN)

    override fun owned(): List<TailnetMachine> {
        val status = (command(listOf("status", "--json")) as? TailscaleReply.Answered)?.json
            ?.takeIf { JsonScalars.str(it, "BackendState") == RUNNING } ?: return emptyList()
        val user = (status["Self"] as? JsonObject)?.let { JsonScalars.str(it, "UserID") }
            ?.takeIf { it.isNotBlank() && it != NO_USER } ?: return emptyList()
        return (status["Peer"] as? JsonObject).orEmpty().values.filterIsInstance<JsonObject>()
            .filter { peer -> online(peer) && !tagged(peer) && JsonScalars.str(peer, "UserID") == user }
            .mapNotNull(::machine)
            .distinctBy { it.name }
            .sortedBy { it.name }
    }

    /** [peer] as a machine to ask: its DNS name's first label, when that is one MagicDNS label, and its addresses. */
    private fun machine(peer: JsonObject): TailnetMachine? {
        val name = JsonScalars.str(peer, "DNSName")?.lowercase()?.trimEnd('.')?.substringBefore('.')
            ?.takeIf(machineName::matches) ?: return null
        val addresses = (peer["TailscaleIPs"] as? JsonArray).orEmpty()
            .mapNotNull { ip -> (ip as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(IpLiterals::parse) }
        return TailnetMachine(name, addresses).takeIf { addresses.isNotEmpty() }
    }

    private fun online(peer: JsonObject): Boolean = (peer["Online"] as? JsonPrimitive)?.booleanOrNull == true

    private fun tagged(peer: JsonObject): Boolean = (peer["Tags"] as? JsonArray)?.isNotEmpty() == true
}
