package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.upstream.codemode.ProcessWaiter
import java.util.UUID

internal fun interface ThreadObservation {
    suspend operator fun invoke(): MailCommand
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
    private data class Claim(val session: String, val turn: String) {
        val id = UUID.randomUUID().toString()
        val refused = CompletableDeferred<Boolean>()
    }

    private class Pending(val message: DesktopProjectMail, val observe: ThreadObservation) {
        var claim: Claim? = null
        var refusedTurn: String? = null

        fun available(turn: String): Boolean = claim == null && refusedTurn != turn
    }

    private val lock = Any()
    private val pending = linkedMapOf<String, Pending>()
    private val changes = MutableStateFlow(0L)
    private val chats = DesktopProjectChatLiveness()
    private val journal = DesktopJournalMail()
    private val messages = setOf("message")

    internal fun offer(message: DesktopProjectMail, observe: ThreadObservation) {
        synchronized(lock) {
            pending.putIfAbsent(message.steerId, Pending(message, observe))
            changes.update { it + 1 }
        }
    }

    internal fun remove(message: DesktopProjectMail) {
        synchronized(lock) {
            val removed = pending.remove(message.steerId) ?: return
            removed.claim?.refused?.cancel()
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
        val claim = pending.values.firstNotNullOfOrNull { item ->
            item.claim?.takeIf { it.id == id && it.session == session }
        }
        claim?.refused?.complete(refused) == true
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
        val verified = head(message.peer)?.takeIf { it.formatted == message.formatted } ?: return null
        val claim = Claim(session, turn)
        synchronized(lock) {
            if (pending[message.steerId] !== item || !item.available(turn)) return null
            item.claim = claim
        }
        scope.launch {
            Cancellables.runCatchingCancellable {
                watch(item, claim)
            }.onFailure { HandledFailures.record("desktop.thread_relay.audit", it) }
        }
        return ThreadDispatch(claim.id, thread, verified.formatted)
    }

    private fun head(peer: String): DesktopProjectMail? {
        val inbox = mail() ?: return null
        val row = inbox.inbox(peer, inbox.readCursor(peer), 1, messages).items.firstOrNull() ?: return null
        return journal.read(peer, row)
    }

    private suspend fun watch(item: Pending, claim: Claim) {
        var refused = withTimeoutOrNull(timing.unknownAuditWaitMs) { claim.refused.await() }
        var command = item.observe()
        if (refused == null && command == MailCommand.ABSENT) {
            // A cold host may still be starting. Keep the ticket, not an active retry loop.
            refused = claim.refused.await()
            command = item.observe()
        }
        if (refused == true && command == MailCommand.ABSENT) {
            synchronized(lock) {
                item.refusedTurn = claim.turn
                item.claim = null
                changes.update { it + 1 }
            }
            return
        }
        // The native reply and the audit append can arrive in either order.
        var grace = timing.unknownAuditWaitMs
        while (command == MailCommand.ABSENT && grace > 0L) {
            waiter.wait(timing.steerStatusPollMs)
            grace -= timing.steerStatusPollMs
            command = item.observe()
        }
        while (command == MailCommand.SUBMITTED && synchronized(lock) { pending[item.message.steerId] === item }) {
            waiter.wait(timing.steerStatusPollMs)
            command = item.observe()
        }
    }
}
