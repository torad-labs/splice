package splice.desktop.steer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.sessions.peer.journal.PeerThreadTicket
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.upstream.codemode.ProcessWaiter
import java.util.UUID

internal fun interface ThreadObservation {
    suspend operator fun invoke(ticket: PeerThreadTicket): MailCommand
}

/** An instruction for the main chat's mod, never a prompt for the main chat. */
public data class ThreadDispatch(val id: String, val thread: String, val text: String)

/**
 * The peer journal owns the queue. A live main chat may claim its own threads' unread heads only.
 * A native "Sent" means dispatched, not entered. Only the recipient's audit or its explicit inbox
 * acknowledgement can advance the cursor. A missing response must not cause a second send.
 */
public class DesktopThreadRelay internal constructor(
    private val store: PeerStore?,
    private val mail: ActivePeerMail,
    private val scope: CoroutineScope,
    private val timing: DesktopDeliveryTiming,
    private val waiter: ProcessWaiter,
) {
    private class Pending(val message: DesktopProjectMail, val observe: ThreadObservation, prior: PeerThreadTicket?) {
        var claim = prior?.takeUnless { it.refused == true }
        var refusedTurn = prior?.takeIf { it.refused == true }?.turn

        fun available(turn: String): Boolean = claim == null && refusedTurn != turn
    }

    private val lock = Any()
    private val pending = linkedMapOf<String, Pending>()
    private val changes = MutableStateFlow(0L)
    private val chats = DesktopProjectChatLiveness()
    private val journal = DesktopJournalMail()
    private val messages = setOf("message")

    // Once both journal files have rolled, another message can legitimately reuse the caller's ID.
    internal fun prior(message: DesktopProjectMail): PeerThreadTicket? =
        mail()?.threadTicket(message.peer)?.takeIf { it.message == message.steerId && it.seq == message.seq }

    /** An idle rescan must not steer mail already offered to the main chat, even before it claims the ticket. */
    internal fun owns(message: DesktopProjectMail): Boolean {
        val offered = synchronized(lock) { pending[message.steerId]?.message }
        return (offered != null && offered.seq == message.seq) || prior(message) != null
    }

    internal fun offer(message: DesktopProjectMail, prior: PeerThreadTicket?, observe: ThreadObservation) {
        val item = Pending(message, observe, prior)
        synchronized(lock) {
            val existing = pending[message.steerId]
            if (existing != null) {
                val seq = message.seq ?: return
                if (seq <= (existing.message.seq ?: 0L)) return
            }
            pending[message.steerId] = item
            if (item.claim == null) changes.update { it + 1 } else follow(item)
        }
    }

    internal fun remove(message: DesktopProjectMail) {
        synchronized(lock) {
            val item = pending[message.steerId] ?: return
            if (item.message.seq != null && item.message.seq != message.seq) return
            pending.remove(message.steerId)
            changes.update { it + 1 }
        }
    }

    /** The caller supplies only its own CLI and turn, never a destination, sender or message body. */
    public suspend fun next(session: String, turn: String, timeoutMs: Long): ThreadDispatch? =
        withTimeoutOrNull(timeoutMs) {
            changes.mapNotNull { take(session, turn) }.first()
        }

    /** A refusal can be tried on a later main-chat turn. Even a positive response is not a receipt. */
    public fun report(session: String, id: String, refused: Boolean): Boolean = synchronized(lock) {
        val item = pending.values.firstOrNull { it.claim?.id == id } ?: return false
        val claim = checkNotNull(item.claim)
        if (claim.session != session || claim.refused != null) return false
        val result = claim.copy(refused = refused)
        checkNotNull(mail()).recordThreadTicket(item.message.peer, result)
        item.claim = result
        true
    }

    internal fun destination(message: DesktopProjectMail) =
        chats.thread(message.peer, store?.get(message.peer)?.cwd)

    private fun take(session: String, turn: String): ThreadDispatch? {
        val candidates = synchronized(lock) {
            pending.values.filter { it.available(turn) }
        }
        return candidates.firstNotNullOfOrNull { item ->
            val target = destination(item.message)?.takeIf { it.mainCli == session }
            if (target == null) null else claim(item, session, turn, target.session)
        }
    }

    private fun claim(item: Pending, session: String, turn: String, thread: String): ThreadDispatch? {
        val message = item.message
        val verified = head(message.peer)?.takeIf {
            it.formatted == message.formatted && (message.seq == null || it.seq == message.seq)
        } ?: return null
        val seq = checkNotNull(verified.seq)
        val claim = PeerThreadTicket(message.steerId, seq, session, turn, UUID.randomUUID().toString())
        synchronized(lock) {
            if (pending[message.steerId] !== item || !item.available(turn)) return null
            // From this write onwards a lost HTTP response is ambiguous, even across a daemon handover.
            checkNotNull(mail()).recordThreadTicket(message.peer, claim)
            message.seq = claim.seq
            item.claim = claim
        }
        follow(item)
        return ThreadDispatch(claim.id, thread, verified.formatted)
    }

    private fun follow(item: Pending) {
        scope.launch {
            Cancellables.runCatchingCancellable {
                watch(item)
            }.onFailure { HandledFailures.record("desktop.thread_relay.audit", it) }
        }
    }

    private fun head(peer: String): DesktopProjectMail? {
        val inbox = mail() ?: return null
        val row = inbox.inbox(peer, inbox.readCursor(peer), 1, messages).items.firstOrNull() ?: return null
        return journal.read(peer, row)
    }

    private fun currentClaim(item: Pending): PeerThreadTicket? = synchronized(lock) {
        if (pending[item.message.steerId] === item) item.claim else null
    }

    private suspend fun watch(item: Pending) {
        // Observe the recipient even when the main chat never reports back. Never repeat the send on silence.
        var grace = timing.unknownAuditWaitMs
        while (true) {
            val claim = currentClaim(item) ?: return
            val command = item.observe(claim)
            if (command == MailCommand.STARTED || command == MailCommand.REJECTED) return
            if (claim.refused == true && command == MailCommand.ABSENT) {
                synchronized(lock) {
                    item.refusedTurn = claim.turn
                    item.claim = null
                    changes.update { it + 1 }
                }
                return
            }
            val slow = grace <= 0L && command == MailCommand.ABSENT
            waiter.wait(if (slow) timing.receiptWaitMs else timing.steerStatusPollMs)
            grace -= timing.steerStatusPollMs
        }
    }
}
