// NEW: peers on the tailnet (docs/specs/door-network.md, "7. Peers on the tailnet", Dec 21, 2026; docs/peers.md,
// "Message a session on another machine"). The sending half: a peer address `<peer>@<machine>` read, where `<machine>`
// is another machine's Tailscale name, and the message posted to that machine's share listener. A target with no `@`,
// or whose machine is this one, stays a local send. The machine is reached only at a tailnet address its name
// resolves to (or, where this machine's DNS does not know it, the address Tailscale lists for it), by that address (so its listener admits the Host whatever the machine's OS calls itself), with no
// proxy and no redirect: a name that resolves off the tailnet is not sent to at all.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): the directory reads each machine's `GET /peers` at
// the tailnet addresses Tailscale lists for it, briefly, and keeps only well-formed entries.
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): a machine's list also holds its plain
// Claude Code sessions (`source: "session"`), each by a free-text name and its session id; one whose name may not be
// shown, or whose id is not one, is skipped. Before the @ of an address may go such a name, spaces and all, and a send
// to such a session names its session id as the `to` the other machine reads (PeerDestination.Machine.to).
package splice.share.client

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.listen.IpLiterals
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.share.server.HostLookup
import splice.share.server.LOCALHOST
import splice.share.server.MACHINE_NAME_PATTERN
import splice.share.server.TailnetIdentity
import splice.share.server.TailnetNames
import splice.share.server.TailnetRead
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/** Where a peer address sends. */
public sealed class PeerDestination {
    /** This machine: [target] is what the local resolution reads (the address without `@<this machine>`). */
    public data class Here(val target: String) : PeerDestination()

    /** Another machine of the tailnet: [peer] is the target there as a person named it, [machine] its Tailscale
     *  name, and [to] what the message names for that machine's resolver: [peer], or a plain session's id. */
    public data class Machine(val peer: String, val machine: String, val to: String = peer) : PeerDestination() {
        /** The address as the sender wrote it, which a sendTo scope names. */
        public val address: String get() = "$peer@$machine"
    }

    /** Nowhere: [reason] says what a peer address looks like. */
    public data class Malformed(val reason: String) : PeerDestination()
}

/** Reads a peer address against this machine's own names: its OS host name ([localName]) and its Tailscale name. */
public class PeerDestinations(private val identity: TailnetIdentity, private val localName: String) {
    private val machineName = Regex(MACHINE_NAME_PATTERN)
    private val peerName = Regex(PEER_PART_PATTERN)
    private val sessions = SessionNames()

    /** Where [to] sends. Blocking: asking Tailscale this machine's name runs its CLI, at most once in a while. */
    public fun route(to: String): PeerDestination {
        if ('@' !in to) return PeerDestination.Here(to)
        val peer = to.substringBefore('@')
        val machine = to.substringAfter('@').lowercase()
        return when {
            to.count { it == '@' } > 1 -> PeerDestination.Malformed("a peer address is <peer>@<machine>, with one @")
            !peerName.matches(peer) && !sessions.safe(peer) -> PeerDestination.Malformed(
                "before the @ goes the session on that machine: its peer name, seat, session name or session id",
            )
            !machineName.matches(machine) -> PeerDestination.Malformed(
                "after the @ goes the other machine's Tailscale name, one label such as build-box " +
                    "(`tailscale status` lists them)",
            )
            here(machine) -> PeerDestination.Here(peer)
            else -> PeerDestination.Machine(peer, machine)
        }
    }

    /** Whether [machine] names this machine: its OS host name, or its name on the tailnet. */
    private fun here(machine: String): Boolean {
        val local = localName.lowercase().trimEnd('.').substringBefore('.')
        if (machine == local || machine == LOCALHOST) return true
        val self = identity.self() as? TailnetRead.Found
        return self?.node?.machine == machine
    }
}

/** The sessions one machine's `GET /peers` answer lists: each peer or seat by its name, display name, seat, whether it
 *  is up and how it receives, and each plain Claude Code session by its name and session id. An entry with no usable
 *  name, or a plain session whose name may not be shown or whose id is not one, is skipped. */
internal class RemotePeerEntries {
    private val peerName = Regex(PEER_PART_PATTERN)
    private val sessions = SessionNames()

    /** The sessions [body] lists, on [machine]. */
    fun of(machine: String, body: JsonObject): List<RemotePeer> =
        (body["peers"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { entry ->
            if (JsonScalars.str(entry, "source") == SESSION_SOURCE) session(machine, entry) else peer(machine, entry)
        }

    private fun peer(machine: String, entry: JsonObject): RemotePeer? {
        val name = JsonScalars.str(entry, "name")?.takeIf(peerName::matches) ?: return null
        return RemotePeer(
            name = name,
            machine = machine,
            displayName = JsonScalars.str(entry, "displayName")?.takeIf(peerName::matches),
            seat = JsonScalars.str(entry, "seat")?.takeIf(peerName::matches),
            alive = alive(entry),
            transport = transport(entry),
        )
    }

    private fun session(machine: String, entry: JsonObject): RemotePeer? {
        val name = JsonScalars.str(entry, "name")?.takeIf(sessions::safe) ?: return null
        val sessionId = JsonScalars.str(entry, "sessionId")?.takeIf(sessions::id) ?: return null
        return RemotePeer(name, machine, alive = alive(entry), transport = transport(entry), sessionId = sessionId)
    }

    private fun alive(entry: JsonObject): Boolean = (entry["alive"] as? JsonPrimitive)?.booleanOrNull != false

    private fun transport(entry: JsonObject): String? = JsonScalars.str(entry, "transport")?.takeIf(peerName::matches)
}

/** What another machine's peer route answered: its status and JSON body, or why there was no usable answer, with the
 *  status that stands for it (503 unreachable, 502 an answer that is not a peer route's) and whether the ask was
 *  sent all the same, so what it asked for may have been done there. */
public sealed class TailnetPeerReply {
    public data class Answered(val status: Int, val body: JsonObject) : TailnetPeerReply() {
        /** Why the machine did not do what it was asked, in its own words when it gave any; null when it did, which its
         *  status alone says. */
        public val refusal: String?
            get() = if (status in HttpStatus.OK..HttpStatus.MAX_SUCCESS) {
                null
            } else {
                JsonScalars.strIfString(body["error"]).ifEmpty { "HTTP $status" }
            }
    }

    public data class Unavailable(val status: Int, val reason: String, val sent: Boolean) : TailnetPeerReply()
}

/** Asks another machine's share listener for its peer routes, at a tailnet address its name resolves to. */
public class TailnetPeerClient(
    private val io: CoroutineDispatcher,
    private val lookup: HostLookup = HostLookup(InetAddress::getAllByName),
    /** Asked when DNS gives the name no tailnet address: Tailscale's own list of its peers (TailnetIdentity). */
    private val names: TailnetNames = TailnetNames { emptyList() },
) {
    private val http = ShareHttp(io)
    private val entries = RemotePeerEntries()
    private val tailnet = listOfNotNull(IpLiterals.prefix(TAILNET_IPV4_RANGE), IpLiterals.prefix(TAILNET_IPV6_RANGE))

    /** Posts [body] (`{"from"?, "to", "text", "id"?}`) to [machine]'s `/peers/send` on [port]. When it went out and no
     *  peer route answered, the reason says that the message may have arrived. */
    public suspend fun send(machine: String, port: Int, body: JsonObject): TailnetPeerReply {
        val base = base(machine, port) ?: return unresolved(machine)
        val reply = reply(machine, http.post(URI.create("$base/peers/send"), body.toString(), PEER_ANSWER_MS))
        return if (reply is TailnetPeerReply.Unavailable && reply.sent) {
            reply.copy(reason = "the message may have arrived, so look before sending it again: ${reply.reason}")
        } else {
            reply
        }
    }

    /** Reads [machine]'s `GET /peers` on [port]: the sessions there this machine may address. */
    public suspend fun list(machine: String, port: Int): TailnetPeerReply {
        val base = base(machine, port) ?: return unresolved(machine)
        return reply(machine, http.get(URI.create("$base/peers")))
    }

    /** The sessions [machine] lists on its `GET /peers` on [port], asked at the tailnet addresses Tailscale holds for
     *  it and waited for [answerMs], as [RemotePeerEntries] reads them. Null when it refuses, cannot be reached, or
     *  answers as no peer route does. */
    public suspend fun peers(machine: TailnetMachine, port: Int, answerMs: Long): List<RemotePeer>? {
        val base = base(machine.addresses.filter(::onTailnet), port) ?: return null
        val reply = reply(machine.name, http.get(URI.create("$base/peers"), answerMs = answerMs))
        val body = (reply as? TailnetPeerReply.Answered)?.takeIf { it.status == HttpStatus.OK }?.body ?: return null
        return entries.of(machine.name, body)
    }

    /** `http://<tailnet address>:<port>` for [machine]: IPv4 first, as Tailscale's own CLI prefers it. Null when the
     *  name resolves to no tailnet address, or to none at all. */
    private suspend fun base(machine: String, port: Int): String? {
        val addresses = withContext(io) {
            Cancellables.runCatchingCancellable { lookup(machine).toList() }.getOrElse { failure ->
                HandledFailures.record("share.tailnet_peers.resolve", failure)
                emptyList()
            }
        }
        val onTailnet = addresses.filter(::onTailnet).ifEmpty {
            withContext(io) { names.addressesOf(machine) }.filter(::onTailnet)
        }
        return base(onTailnet, port)
    }

    /** The base URL at the first of [onTailnet], IPv4 before IPv6; null for none. */
    private fun base(onTailnet: List<InetAddress>, port: Int): String? {
        val chosen = onTailnet.firstOrNull { it is Inet4Address } ?: onTailnet.firstOrNull { it is Inet6Address }
        return chosen?.let { address ->
            val host = if (address is Inet6Address) "[${address.hostAddress}]" else address.hostAddress
            "http://$host:$port"
        }
    }

    private fun onTailnet(address: InetAddress): Boolean = tailnet.any { it.holds(address) }

    private fun unresolved(machine: String): TailnetPeerReply = TailnetPeerReply.Unavailable(
        HttpStatus.SERVICE_UNAVAILABLE,
        "$machine resolves to no tailnet address here, and Tailscale lists no peer by that name: is it on " +
            "your tailnet? (`tailscale status` lists the names)",
        sent = false,
    )

    /** [answer] as the peer routes' answer: their JSON passed on as it is, and anything else said in words. */
    private fun reply(machine: String, answer: ShareAnswer): TailnetPeerReply {
        val answered = when (answer) {
            is ShareAnswer.Unreachable -> return unanswered(machine, answer)
            is ShareAnswer.Answered -> answer
        }
        val body = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, answered.body)
        val success = answered.status in HttpStatus.OK..HttpStatus.MAX_SUCCESS
        return when {
            body != null && (success || JsonScalars.str(body, "error") != null) ->
                TailnetPeerReply.Answered(answered.status, body)
            answered.status == HttpStatus.NOT_FOUND -> TailnetPeerReply.Answered(
                HttpStatus.NOT_FOUND,
                error(
                    "$machine takes no peer messages: share mode is removed, and a machine that has upgraded " +
                        "no longer answers them at its address",
                ),
            )
            body != null ->
                TailnetPeerReply.Answered(answered.status, error("$machine refused: ${http.said(answered.body)}"))
            else -> TailnetPeerReply.Unavailable(
                HttpStatus.BAD_GATEWAY,
                "$machine answered HTTP ${answered.status}, but not as a peer route does",
                sent = true,
            )
        }
    }

    private fun unanswered(machine: String, answer: ShareAnswer.Unreachable): TailnetPeerReply {
        val what = if (answer.sent) "gave no answer" else "can't be reached"
        return TailnetPeerReply.Unavailable(
            HttpStatus.SERVICE_UNAVAILABLE,
            "$machine $what: ${answer.why}",
            answer.sent,
        )
    }

    private fun error(reason: String): JsonObject = buildJsonObject { put("error", reason) }
}

// why: the session on the other machine is named as the local resolution names one (peer name, seat, display name,
// session id, cc-<pid>): letters, digits, spaces and `._:-`, 128 at most, never an `@` or a quote.
private const val PEER_PART_PATTERN = "^[A-Za-z0-9][A-Za-z0-9 ._:-]{0,127}$"

// why: Tailscale hands its peers addresses from 100.64.0.0/10 and fd7a:115c:a1e0::/48; a name resolving anywhere else
// is not a machine of the tailnet, and a message is not sent there.
private const val TAILNET_IPV4_RANGE = "100.64.0.0/10"

// why: Tailscale's IPv6 range, the same rule as the IPv4 one above.
private const val TAILNET_IPV6_RANGE = "fd7a:115c:a1e0::/48"

// why: the other machine asks Tailscale who sent (2 s at most) and hands the message to a socket (5 s at most);
// ten seconds hears its answer and still says a hung machine.
private const val PEER_ANSWER_MS = 10_000L
