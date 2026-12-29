package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import splice.core.harness.HarnessPeerConfig
import splice.core.harness.HarnessPeerProtocol
import splice.sessions.note.PeerTarget
import splice.sessions.note.PeerTargets
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRefusal
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionClient
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRoute
import splice.sessions.registry.SessionStatus
import splice.upstream.codemode.ProcessDispatchers

/** The delivery boundary after the common principal, target, pin, scope and rate checks. */
internal fun interface HarnessPeerDriver {
    public suspend fun deliver(message: HarnessPeerMessage): SendOutcome
}

internal data class HarnessPeerMessage(
    public val target: SessionRecord,
    public val text: String,
    public val sender: PeerSender,
    public val id: String?,
    public val local: LocalPeerBinding? = null,
    public val inbox: SessionRecord? = null,
)

internal data class HarnessPeerResolution(
    public val target: PeerTarget,
    public val local: LocalPeerBinding? = null,
    public val seat: SeatdSeat? = null,
)

internal data class LocalPeerBinding(public val config: HarnessPeerConfig, public val owner: NativeProcess)

public class HarnessPeerDrivers(
    private val parts: PeerParts,
    private val desktopDiscovery: DesktopProjectChatDiscovery? = null,
) {
    private val projectId = Regex("dp-[0-9a-f]{28}")
    private val targets = PeerTargets(parts.registry)
    private val processes = PeerOwnerProcesses()
    private val native = NativeSocketPeerDriver(parts.outbox)
    private val acp = AcpPeerDriver(native)
    private val codex = CodexAppServerPeerDriver(native)
    private val fallback = LocalPeerDelivery(ProcessDispatchers().io())

    /** Resolves by peer name, session ID, readable seat/display name, or `cc-<pid>` to a Splice socket target. */
    internal suspend fun resolve(query: String): HarnessPeerResolution {
        var snap = parts.routingSnapshot()
        // A full Project ID names that exact chat, even if another peer advertises it as a label.
        if (projectId.matches(query) && query !in snap.peers) {
            registerDesktopChatOnDemand(query)?.let { return HarnessPeerResolution(it) }
            snap = parts.routingSnapshot()
        }
        val peer = PeerSeatTargets.findPeer(snap, query) ?: return resolveUnregistered(query)
        val owner = if (peer.name.startsWith("dp-")) null else snap.nativeOwners[peer.name]
        if (owner != null && !processes.live(owner)) {
            return HarnessPeerResolution(PeerTarget.NotRunning("the peer owner has exited"))
        }
        val resolved = registeredTarget(snap, peer, owner)
        val label = snap.labels[peer.name]
        val seat = parts.seatd?.resolveSeat(query, owner?.pid, peer.sessionId, label?.seat)
        return resolved.copy(seat = seat)
    }

    /** Registers the Desktop Project chat [query] names and starts its helper; why it cannot be sent to, or null. */
    private suspend fun registerDesktopChatOnDemand(query: String): PeerTarget? =
        when (val chat = desktopDiscovery?.registerIfPresent(parts.store, query)) {
            null -> PeerTarget.None("no active Desktop Project chat has that ID")
            is PeerRegistration.Refused -> PeerTarget.NotRunning(refusedChat(query, chat))
            is PeerRegistration.Registered -> {
                parts.helpers?.start(query)
                null
            }
        }

    private fun refusedChat(query: String, chat: PeerRegistration.Refused): String {
        val said = "the Desktop Project chat could not be registered as a peer: ${chat.reason}"
        return if (chat.why == PeerRefusal.TAKEN) "$said; `splice peer revoke $query` frees the name" else said
    }

    private suspend fun resolveUnregistered(query: String): HarnessPeerResolution {
        val direct = targets.resolve(query)
        if (direct !is PeerTarget.None) {
            val rec = (direct as? PeerTarget.One)?.record
            val seat = rec?.let { parts.seatd?.resolveSeat(query, it.process.pid, it.sessionId) }
            return HarnessPeerResolution(direct, seat = seat)
        }
        val liveSeat = parts.seatd?.resolveSeat(query)?.takeIf { it.alive }
            ?: return HarnessPeerResolution(direct)
        val record = PeerSeatTargets.registryRecordFor(parts.registry.read(), liveSeat)
        val target = if (record == null || record.process.messagingSocketPath == null) {
            PeerTarget.NoSocket("seat '${liveSeat.seat}' has no Splice peer socket")
        } else {
            named(record, targets.resolveRecord(record, liveSeat.seat), record.name ?: liveSeat.seat)
        }
        return HarnessPeerResolution(target, seat = liveSeat)
    }

    private fun registeredTarget(
        snap: PeerSnapshot,
        peer: PeerConfig,
        owner: NativeProcess?,
    ): HarnessPeerResolution {
        val harness = snap.harnesses[peer.name]
        val config = config(harness)
        val isLocal = config?.driver == HarnessPeerProtocol.COMMAND || config?.driver == HarnessPeerProtocol.WEBHOOK
        val target = when {
            harness != null && config?.autoSubscribe != true -> PeerTarget.NotRunning("the harness peer is not enabled")
            config != null && isLocal -> return localTarget(peer, config, owner)
            peer.name in snap.nativeInboxes -> inboxTarget(snap, peer.name)
            else -> targets.resolve(peer.name)
        }
        return HarnessPeerResolution(target)
    }

    private fun inboxTarget(snap: PeerSnapshot, name: String): PeerTarget {
        val inbox = ownerRecord(name, snap) ?: return PeerTarget.NoSocket("the peer's harness has no live inbox")
        return named(inbox, targets.resolveRecord(inbox, name), name)
    }

    /** [record] under [name] when [checked] found it alone on its socket, else why it was not. */
    private fun named(record: SessionRecord, checked: PeerTarget, name: String): PeerTarget =
        if (checked is PeerTarget.One) PeerTarget.One(record.copy(name = name)) else checked

    public fun ownerRecord(name: String, snap: PeerSnapshot = parts.store.snapshot): SessionRecord? {
        val owner = snap.nativeOwners[name]?.takeIf(processes::live) ?: return null
        return PeerSeatTargets.ownerRecordFor(parts.registry.read(), owner, legacy = name !in snap.harnesses)
    }

    /** Agent-to-agent delivery uses local bindings or Splice's UDS sockets — never `seatd` seated messaging. */
    internal suspend fun deliver(message: HarnessPeerMessage): SendOutcome =
        message.local?.let { deliverLocal(message, it) } ?: deliverSocket(message)

    private suspend fun deliverSocket(message: HarnessPeerMessage): SendOutcome {
        val snap = parts.routingSnapshot()
        val peer = message.target.name?.let(snap.peers::get) ?: return native.deliver(message)
        val owner = if (peer.name.startsWith("dp-")) null else snap.nativeOwners[peer.name]
        if (owner != null && !processes.live(owner)) return SendOutcome.Failed("the peer owner has exited")
        return dispatch(snap, message, peer)
    }

    private suspend fun dispatch(snap: PeerSnapshot, message: HarnessPeerMessage, peer: PeerConfig): SendOutcome {
        val config = config(snap.harnesses[peer.name])
        return when {
            config?.driver == HarnessPeerProtocol.ACP && peer.name in snap.nativeInboxes ->
                acp.deliver(message.copy(inbox = ownerRecord(peer.name, snap)))
            message.target.sessionId != peer.sessionId -> native.deliver(message)
            peer.name in snap.codexes -> codex.deliver(message)
            else -> native.deliver(message)
        }
    }

    private suspend fun deliverLocal(message: HarnessPeerMessage, binding: LocalPeerBinding): SendOutcome {
        val snap = parts.store.snapshot
        val name = message.target.name.orEmpty()
        val sameSession = snap.peers[name]?.sessionId == message.target.sessionId
        val config = config(snap.harnesses[name])
        val owner = snap.nativeOwners[name]
        val current = if (config != null && owner != null) LocalPeerBinding(config, owner) else null
        return if (sameSession && current == binding) {
            fallback.deliver(message)
        } else {
            SendOutcome.Refused(HttpStatusCode.Conflict.value, "the target is no longer the resolved peer")
        }
    }

    private fun config(harness: String?): HarnessPeerConfig? =
        parts.harnesses.entries.firstOrNull { it.wire == harness }?.peer

    private fun localTarget(
        peer: PeerConfig,
        config: HarnessPeerConfig,
        owner: NativeProcess?,
    ): HarnessPeerResolution {
        if (owner == null) return HarnessPeerResolution(PeerTarget.NotRunning("the peer has no live harness owner"))
        val record = SessionRecord(
            peer.sessionId,
            peer.name,
            SessionStatus(),
            SessionRoute.Unknown,
            SessionAvailability.LIVE,
            SessionProcess(owner.pid, peer.cwd, null, null, null, procStart = owner.procStart),
            SessionClient(null, null),
        )
        return HarnessPeerResolution(PeerTarget.One(record), LocalPeerBinding(config, owner))
    }

    internal object PeerSeatTargets {
        fun findPeer(store: splice.sessions.peer.store.PeerStore, query: String): PeerConfig? =
            findPeer(store.snapshot, query)

        fun findPeer(snap: PeerSnapshot, query: String): PeerConfig? {
            val peers = snap.peers.values
            return snap.peers[query]
                ?: peers.singleOrNull { it.sessionId == query }
                ?: peers.singleOrNull { snap.labels[it.name]?.seat == query }
                ?: peers.singleOrNull { snap.labels[it.name]?.displayName == query }
        }

        /** The one running record of [owner]: its pid at its kernel start. A [legacy] registration, made with no
         *  harness, also takes a record that says no start. */
        fun ownerRecordFor(records: List<SessionRecord>, owner: NativeProcess, legacy: Boolean): SessionRecord? =
            records.singleOrNull {
                it.availability != SessionAvailability.GONE && it.process.pid == owner.pid &&
                    (it.process.procStart == owner.procStart || (legacy && it.process.procStart == null))
            }

        fun registryRecordFor(records: List<SessionRecord>, seat: SeatdSeat): SessionRecord? {
            val live = records.filter { it.availability != SessionAvailability.GONE }
            val byPid = seat.pid?.let { pid -> live.singleOrNull { it.process.pid == pid } }
            val bySession = seat.hostSession?.let { sid -> live.singleOrNull { it.sessionId == sid } }
            val byName = live.singleOrNull { it.name == seat.seat }
            return byPid ?: bySession ?: byName
        }
    }
}

private class NativeSocketPeerDriver(private val outbox: PeerOutbox?) : HarnessPeerDriver {
    override suspend fun deliver(message: HarnessPeerMessage): SendOutcome =
        outbox?.send(message.target, message.text, message.sender, message.id)
            ?: SendOutcome.Failed("peer messaging is not available in this build")
}

private class AcpPeerDriver(private val socket: HarnessPeerDriver) : HarnessPeerDriver {
    override suspend fun deliver(message: HarnessPeerMessage): SendOutcome {
        val inbox = message.inbox
        val sameSession = inbox?.sessionId == message.target.sessionId
        return if (sameSession && inbox?.process?.sameAs(message.target.process) == true) {
            socket.deliver(message)
        } else {
            SendOutcome.Failed("the ACP session no longer owns its inbox")
        }
    }
}

/** The socket feeds Codex's existing journal and startTurn consumer; a socket write is not a started turn. */
private class CodexAppServerPeerDriver(private val socket: HarnessPeerDriver) : HarnessPeerDriver {
    override suspend fun deliver(message: HarnessPeerMessage): SendOutcome {
        val outcome = socket.deliver(message)
        return if (outcome is SendOutcome.Submitted) outcome.copy(submission = PeerSubmission.QUEUED) else outcome
    }
}
