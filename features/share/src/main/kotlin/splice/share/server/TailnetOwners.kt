// Peers on the tailnet (docs/specs/door-network.md, "7. Peers on the tailnet", Dec 21, 2026). Who this machine and the
// machines it sends to are, as Tailscale says: a sender reads its own name and another machine's addresses here
// (PeerDestinations, TailnetPeerClient). The check of who may send to this machine went with the share listener that
// took those messages.
package splice.share.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.listen.IpLiterals
import splice.core.util.ElapsedClock
import splice.core.util.JsonScalars
import splice.core.util.MonoClock
import java.net.InetAddress

/** One machine of the tailnet as Tailscale reports it: the [userId] that logged it in, its MagicDNS short name
 *  ([machine], null when Tailscale gives none splice can show), and whether it is [tagged]. */
public data class TailnetNode(val userId: String?, val machine: String?, val tagged: Boolean)

/** The addresses Tailscale holds for one machine of the tailnet, by its MagicDNS short name. Blocking. */
public fun interface TailnetNames {
    public fun addressesOf(machine: String): List<InetAddress>
}

/** What asking Tailscale about one machine came to. */
public sealed class TailnetRead {
    public data class Found(val node: TailnetNode) : TailnetRead()

    public data class Failed(val reason: String) : TailnetRead()
}

/** Who this machine and the machines that reach it are on the tailnet, as [command] reads them. This machine's own
 *  identity is kept for a short while, since every message asks it; a peer's is kept for seconds only, since a tailnet
 *  address can move to another node. A failed read is never kept. */
public class TailnetIdentity(
    private val command: TailscaleCommand,
    private val clock: ElapsedClock = ElapsedClock(MonoClock::nowMs),
) : TailnetNames {
    private val lock = Any()
    private val machineName = Regex(MACHINE_NAME_PATTERN)
    private var self: Held? = null
    private val peers = LinkedHashMap<String, Held>()

    private data class Held(val at: Long, val node: TailnetNode)

    /** This machine on its tailnet: the user that logged it in and its own MagicDNS name. */
    public fun self(): TailnetRead {
        val now = clock()
        synchronized(lock) { self?.takeIf { now - it.at < SELF_KEPT_MS } }?.let { return TailnetRead.Found(it.node) }
        val read = when (val reply = command(listOf("status", "--json", "--peers=false"))) {
            is TailscaleReply.Failed -> TailnetRead.Failed(reply.reason)
            is TailscaleReply.Answered -> selfOf(reply.json)
        }
        if (read is TailnetRead.Found) synchronized(lock) { self = Held(now, read.node) }
        return read
    }

    /** The node that holds [ip] on the tailnet, as `tailscale whois` names it. */
    public fun whois(ip: InetAddress): TailnetRead {
        val key = ip.hostAddress
        val now = clock()
        synchronized(
            lock,
        ) { peers[key]?.takeIf { now - it.at < PEER_KEPT_MS } }?.let { return TailnetRead.Found(it.node) }
        val read = when (val reply = command(listOf("whois", "--json", key))) {
            is TailscaleReply.Failed -> TailnetRead.Failed(reply.reason)
            is TailscaleReply.Answered -> nodeOf(reply.json)
        }
        if (read is TailnetRead.Found) {
            synchronized(lock) {
                peers.remove(key)
                peers[key] = Held(now, read.node)
                if (peers.size > PEERS_KEPT) peers.remove(peers.keys.first())
            }
        }
        return read
    }

    /** The tailnet addresses Tailscale holds for the peer whose MagicDNS short name is [machine], whatever this
     *  machine's own DNS knows: a machine with Tailscale's DNS turned off cannot resolve its peers' names, and Tailscale
     *  still knows them. Matched by that name alone, which Tailscale keeps unique in a tailnet; a host name is not.
     *  Empty when Tailscale names no such peer or cannot be asked. */
    override fun addressesOf(machine: String): List<InetAddress> {
        val reply = command(listOf("status", "--json")) as? TailscaleReply.Answered ?: return emptyList()
        val peers = reply.json["Peer"] as? JsonObject ?: return emptyList()
        return peers.values.filterIsInstance<JsonObject>()
            .filter { peer -> machine(JsonScalars.str(peer, "DNSName")?.substringBefore('.')) == machine }
            .flatMap { peer -> (peer["TailscaleIPs"] as? JsonArray).orEmpty() }
            .mapNotNull { ip -> (ip as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(IpLiterals::parse) }
    }

    /** This machine out of `status --json`: Self's user and the first label of its DNS name, while Tailscale runs. */
    private fun selfOf(json: JsonObject): TailnetRead {
        val state = JsonScalars.str(json, "BackendState")
        val me = json["Self"] as? JsonObject ?: JsonObject(emptyMap())
        val user = JsonScalars.str(me, "UserID")?.takeIf { it.isNotBlank() && it != NO_USER }
        if (state != RUNNING || user == null) {
            return TailnetRead.Failed(
                "Tailscale is not running and logged in here (its state is ${state ?: "unknown"})",
            )
        }
        val name = JsonScalars.str(me, "DNSName")?.substringBefore('.') ?: JsonScalars.str(me, "HostName")
        return TailnetRead.Found(TailnetNode(user, machine(name), tagged(me)))
    }

    /** The node out of `whois --json`: its owner's profile id, its computed MagicDNS name, and its tags. */
    private fun nodeOf(json: JsonObject): TailnetRead {
        val node = json["Node"] as? JsonObject ?: return TailnetRead.Failed("tailscale whois named no node")
        val user = JsonScalars.str(json["UserProfile"] as? JsonObject, "ID")?.takeIf { it.isNotBlank() }
        val name = JsonScalars.str(node, "ComputedName") ?: JsonScalars.str(node, "Name")?.substringBefore('.')
        return TailnetRead.Found(TailnetNode(user, machine(name), tagged(node)))
    }

    private fun tagged(node: JsonObject): Boolean = (node["Tags"] as? JsonArray)?.isNotEmpty() == true

    /** [name] lowercased, when it is one DNS label; null for anything else. */
    private fun machine(name: String?): String? = name?.lowercase()?.trimEnd('.')?.takeIf(machineName::matches)
}

/** One DNS label, as MagicDNS names a machine: what a peer address's `@<machine>` must be. */
public const val MACHINE_NAME_PATTERN: String = "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$"

// why: `tailscale status` says Running only once tailscaled is up and logged in; any other state has no user to trust.
internal const val RUNNING = "Running"

// why: Tailscale reports user 0 for a machine that is not logged in; no real user has that id.
internal const val NO_USER = "0"

// why: this machine's owner changes only by a logout and login, which a short while still catches; every message asks.
private const val SELF_KEPT_MS = 30_000L

// why: a tailnet address can be handed to another node; seconds bound a burst's CLI runs and outlive no such move.
private const val PEER_KEPT_MS = 5_000L

// why: the machines one person sends from at once; an older entry is dropped first, so the map stays small.
private const val PEERS_KEPT = 64
