package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.peer.journal.PeerThreadTicket
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.DesktopProjectDelivery
import splice.sessions.peercontrol.PeerMail
import splice.sessions.peercontrol.ReceiptOutcome
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.util.concurrent.ConcurrentHashMap

private const val JOURNAL_WAIT_ATTEMPTS: Int = 20
private const val JOURNAL_WAIT_STEP_MS: Long = 25L
private const val QUEUED_REASON = "Desktop queued the message; waiting for the command to start"
private const val THREAD_REASON = "Queued in the Project inbox until its main chat can send to this thread"
private const val THREAD_PENDING_REASON = "Waiting for the Project thread to confirm the handoff; not sending it again"
private const val NEXT_TURN_REASON = "Waiting in the Project inbox for the chat’s next turn"
private const val DEFAULT_RECEIPT_WAIT_MS: Long = 5_000L
private const val DEFAULT_STEER_STATUS_POLL_MS: Long = 1_000L
private const val DEFAULT_UNKNOWN_AUDIT_WAIT_MS: Long = 5_000L
private const val DEFAULT_UNKNOWN_AUDIT_STEP_MS: Long = 250L
private const val RECOVERY_PAGE_SIZE: Int = 100
private const val ARCHIVED_REASON: String = "desktop project chat was archived or removed"

/** Supplies the currently opened [DesktopSteer] mailbox, or null when Desktop is closed. */
public fun interface ActiveDesktopSteer {
    public operator fun invoke(): DesktopSteer?
}

/** Supplies the active [PeerMail] store, or null when peer messaging is unwired. */
public fun interface ActivePeerMail {
    public operator fun invoke(): PeerMail?
}

/** Builds a [DesktopPeerReceipt] for an unread message recovered from disk on daemon startup. */
public fun interface RecoveredReceiptFactory {
    public fun create(peer: String, msgId: String, sender: String, senderAddress: String): DesktopPeerReceipt?
}

/** Timing knobs for [DesktopPeerDirectDelivery], with production defaults and tighter values for tests. */
public data class DesktopDeliveryTiming(
    val receiptWaitMs: Long = DEFAULT_RECEIPT_WAIT_MS,
    val steerStatusPollMs: Long = DEFAULT_STEER_STATUS_POLL_MS,
    val unknownAuditWaitMs: Long = DEFAULT_UNKNOWN_AUDIT_WAIT_MS,
    val unknownAuditStepMs: Long = DEFAULT_UNKNOWN_AUDIT_STEP_MS,
)

/**
 * The journal orders live and recovered mail. A live turn or Project owner can take the unread
 * head directly. A running main chat can also dispatch its own thread's mail. An uncertain
 * handoff blocks later entries. Only startup replays receipts owed for explicit inbox reads.
 */
public class DesktopPeerDirectDelivery(
    private val steer: ActiveDesktopSteer,
    private val mail: ActivePeerMail,
    private val log: LogSink,
    private val store: PeerStore? = null,
    private val receiptFor: RecoveredReceiptFactory? = null,
    private val timing: DesktopDeliveryTiming = DesktopDeliveryTiming(),
    private val waiter: ProcessWaiter = ProcessWaiter(),
    private val lifecycle: LifecycleScope = LifecycleScope(ProcessDispatchers().io()),
    private val scope: CoroutineScope = lifecycle,
) : DesktopProjectDelivery, AutoCloseable {
    private sealed class Work
    private data object Idle : Work()

    private class DeliveryTask(
        val message: DesktopProjectMail,
        val audit: DesktopChatAuditCheck,
        val receipt: DesktopPeerReceipt?,
        val recovered: Boolean = false,
    ) : Work() {
        val peer = message.peer
        val msgId = message.id
        var handoff: ProjectSteerHandoff? = null
        var command = MailCommand.ABSENT
        var lastReason: String? = null

        fun entered(active: ActiveDesktopSteer): Boolean =
            handoff != null && active()?.status(message.steerId)?.delivery == SteerDelivery.ENTERED

        fun waitsForMain(threads: DesktopThreadRelay): Boolean {
            if (threads.owns(message)) return true
            if (!recovered || handoff != null) return false
            return threads.destination(message) != null
        }

        suspend fun waitingForThread(ticket: PeerThreadTicket?) {
            val reason = when {
                command == MailCommand.SUBMITTED -> QUEUED_REASON
                ticket == null || ticket.refused == true -> THREAD_REASON
                else -> THREAD_PENDING_REASON
            }
            waiting(reason)
        }

        suspend fun waiting(reason: String) {
            if (reason != lastReason) {
                receipt?.send(DeliveryStatus.HELD, reason)
                lastReason = reason
            }
        }
    }

    private data class PeerWorker(
        val channel: Channel<Work> = Channel(Channel.UNLIMITED),
        val queuedIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    /** Native thread delivery is carried by the main chat's mod, not by a new CLI. */
    public val threads: DesktopThreadRelay = DesktopThreadRelay(store, mail, scope, timing, waiter)

    private val liveness = DesktopProjectChatLiveness()
    private val journalMail = DesktopJournalMail()
    private val messageKinds = setOf("message")
    private val workers = ConcurrentHashMap<String, PeerWorker>()

    override fun deliver(
        peer: String,
        msgId: String,
        senderName: String,
        text: String,
        receipt: DesktopPeerReceipt?,
    ) {
        if (!peer.startsWith("dp-")) return
        val cwd = store?.get(peer)?.cwd
        val message = DesktopProjectMail(peer, msgId, senderName, text)
        enqueue(DeliveryTask(message, DesktopChatAuditCheck(message, cwd, recovering = false, 0L), receipt))
    }

    /**
     * Synchronously enqueues unread authenticated messages across all registered `dp-...` peers in `seq` order.
     * Call before accepting new HTTP sends so recovered messages always precede newly arriving ones.
     */
    public fun startRecovery() {
        steer()?.projectOwners?.inbox = this
        val peerStore = store ?: return
        Cancellables.runCatchingCancellable {
            val peerMail = mail() ?: return
            peerStore.list()
                .filter { it.name.startsWith("dp-") }
                .forEach { entry ->
                    val peer = entry.name
                    val read = peerMail.readCursor(peer)
                    scope.launch {
                        Cancellables.runCatchingCancellable { acknowledge(peer, 0L, read) }.onFailure { failure ->
                            HandledFailures.record("desktop.peer_direct.owed_receipts", failure)
                            val reason = SafeFailureText.render(failure)
                            log("[desktop-peer] receipts for ${LogSafe.str(peer)} failed: $reason\n")
                        }
                    }
                    enqueueUnread(peer, peerMail, read)
                }
        }.onFailure { failure ->
            HandledFailures.record("desktop.peer_direct.recover", failure)
            log("[desktop-peer] startup recovery failed: ${SafeFailureText.render(failure)}\n")
        }
    }

    /** A read cursor alone does not say whether the command started. Only return ID-bound positive evidence. */
    override fun confirmedAt(peer: String, id: String, sender: String): Long? {
        val peerMail = mail() ?: return null
        val seq = peerMail.seqOfMessage(peer, id) ?: return null
        val row = peerMail.inbox(peer, seq - 1L, 1, messageKinds).items.singleOrNull()
        val journaledAt = JsonScalars.long(row, "at") ?: return null
        val message = row?.let { journalMail.read(peer, it) }
            ?.takeIf { it.seq == seq && it.id == id && it.sender == sender } ?: return null
        val handoff = steer()?.acceptedPeer(message)
        val audit = DesktopChatAuditCheck(message, store?.get(peer)?.cwd, recovering = true, journaledAt)
        // The audit goes before the wake, whose own look at the log does not know the handoff. Once the journal has
        // rolled, an id can be used again: a start from before this row was an earlier message's.
        return listOfNotNull(handoff?.enteredAt, audit.startedAt(handoff), audit.deliveredWakeAt())
            .firstOrNull { it >= journaledAt }
    }

    /** The receipts go on when the request that asked for them ends; one this daemon does not get to, or that could not
     *  be delivered, is owed by the next. Between a receipt and the note that it went, a stop makes the next daemon
     *  send it again. Each is sent by what was kept of its message, since the journal can have a later one there. */
    override suspend fun acknowledge(peer: String, after: Long, through: Long) {
        val inbox = mail() ?: return
        scope.async {
            val owed = inbox.acknowledged(peer).filter { !it.told && it.seq in (after + 1)..through }
            for (letter in owed) {
                val row = letter.row
                val receipt = journalMail.read(peer, row)?.let {
                    threads.remove(it)
                    receiptForRow(it, row)
                }
                val outcome = receipt?.send(DeliveryStatus.DELIVERED, "Acknowledged by the Project inbox")
                    ?: ReceiptOutcome.NO_RECIPIENT
                if (outcome != ReceiptOutcome.FAILED) inbox.told(peer, letter.seq)
            }
        }.await()
    }

    /** Order the rescan behind the current handoff. The idle event and its MISSED receipt may
     * arrive in either order; scanning here would skip the very ID still marked in flight. */
    internal fun idle(peer: String) {
        workers[peer]?.channel?.trySend(Idle)
    }

    /** Idle rescans only unread mail. The startup pass and the inbox own any receipts still in flight. */
    private fun enqueueUnread(peer: String, peerMail: PeerMail, after: Long) {
        var cursor = after
        var more = true
        while (more) {
            val page = peerMail.inbox(peer, after = cursor, limit = RECOVERY_PAGE_SIZE, kinds = messageKinds)
            page.items.forEach { item -> parseRecoveredTask(peer, item)?.let(::enqueue) }
            more = page.items.isNotEmpty() && page.next > cursor
            if (more) cursor = page.next
        }
    }

    private fun parseRecoveredTask(peer: String, item: JsonObject): DeliveryTask? {
        val message = journalMail.read(peer, item) ?: return null
        val at = JsonScalars.long(item, "at") ?: 0L
        val audit = DesktopChatAuditCheck(message, store?.get(peer)?.cwd, recovering = true, at)
        return DeliveryTask(message, audit, receiptForRow(message, item), recovered = true)
    }

    private fun receiptForRow(message: DesktopProjectMail, item: JsonObject): DesktopPeerReceipt? {
        val from = item.getValue("from") as JsonObject
        val address = JsonScalars.str(from, "address")?.takeIf(String::isNotBlank) ?: return null
        val factory = receiptFor ?: return null
        return DesktopPeerReceipt { status, detail ->
            var sink = factory.create(message.peer, message.id, message.sender, address)
            if (sink == null) {
                log("[desktop-peer] waiting for receipt helper for ${LogSafe.str(message.peer)}\n")
            }
            while (sink == null && store?.get(message.peer) != null) {
                waiter.wait(timing.receiptWaitMs)
                sink = factory.create(message.peer, message.id, message.sender, address)
            }
            sink?.send(status, detail) ?: ReceiptOutcome.FAILED
        }
    }

    private fun enqueue(task: DeliveryTask) {
        val worker = workers.computeIfAbsent(task.peer) { PeerWorker().also { startWorker(task.peer, it) } }
        if (!worker.queuedIds.add(task.msgId)) return
        worker.channel.trySend(task)
    }

    private fun startWorker(peer: String, worker: PeerWorker) {
        scope.launch {
            for (task in worker.channel) {
                Cancellables.runCatchingCancellable {
                    when (task) {
                        Idle -> mail()?.let { enqueueUnread(peer, it, it.readCursor(peer)) }
                        is DeliveryTask -> processTask(task)
                    }
                }.onFailure { failure ->
                    if (task is DeliveryTask) task.waiting(NEXT_TURN_REASON)
                    HandledFailures.record("desktop.peer_direct.deliver", failure)
                    log(
                        "[desktop-peer] direct delivery failed for ${LogSafe.str(peer)}: " +
                            "${SafeFailureText.render(failure)}\n",
                    )
                }
                if (task is DeliveryTask) worker.queuedIds.remove(task.msgId)
            }
        }
    }

    private suspend fun processTask(task: DeliveryTask) {
        if (task.message.seq == null) task.message.seq = waitForJournal(task.peer, task.msgId)
        val active = steer()
        task.handoff = active?.acceptedPeer(task.message)
        if (!drainEarlier(task)) return hold(task)
        if (task.recovered && task.audit.deliveredWakeAt() != null) {
            finish(task, DeliveryStatus.DELIVERED)
            return
        }
        if (settled(task)) return
        if (tryHandoff(task, active)) return
        hold(task)
    }

    private suspend fun tryHandoff(task: DeliveryTask, active: DesktopSteer?): Boolean {
        if (task.command == MailCommand.SUBMITTED) {
            task.waiting(QUEUED_REASON)
            if (!task.audit.hasNativeCommand) return confirmUnknown(task)
            // The host already took this input. A restart while the thread waits on a card must
            // neither resend it nor abandon the matching command start when the card is answered.
            while (!isAlreadyRead(task.peer, task.msgId) && !settled(task)) waiter.wait(timing.steerStatusPollMs)
            return true
        }
        if (active == null || task.waitsForMain(threads)) return false
        return trySteer(task, active)
    }

    /** A live send is also a chance to drain older, still unread mail. Stop at the first uncertain entry. */
    private suspend fun drainEarlier(task: DeliveryTask): Boolean {
        val inbox = mail() ?: return true
        val seq = task.message.seq ?: return false
        var cursor = inbox.readCursor(task.peer)
        while (cursor < seq) {
            val row = inbox.inbox(task.peer, cursor, 1, messageKinds).items.singleOrNull() ?: break
            if (JsonScalars.long(row, "seq") == seq) return true
            if (!drainHead(task, row)) return false
            cursor = inbox.readCursor(task.peer)
        }
        return cursor >= seq
    }

    private suspend fun drainHead(task: DeliveryTask, row: JsonObject): Boolean {
        // Startup recovery already queued every row in order.
        if (task.recovered) return false
        val older = parseRecoveredTask(task.peer, row) ?: return false
        if (threads.owns(older.message)) return false
        processTask(older)
        return isAlreadyRead(task.peer, older.msgId)
    }

    private suspend fun hold(task: DeliveryTask) {
        val status = steer()?.status(task.message.steerId)?.delivery
        val canRelay = task.handoff == null || status == SteerDelivery.MISSED
        when {
            task.command == MailCommand.SUBMITTED -> task.waiting(QUEUED_REASON)
            canRelay && threads.destination(task.message) != null -> {
                val ticket = threads.prior(task.message)
                task.waitingForThread(ticket)
                threads.offer(task.message, ticket) { dispatch ->
                    if (settled(task)) return@offer MailCommand.STARTED
                    task.waitingForThread(dispatch)
                    task.command
                }
            }
            else -> task.waiting(NEXT_TURN_REASON)
        }
        followEntry(task)
    }

    private fun followEntry(task: DeliveryTask) {
        if (task.handoff == null) return
        steer()?.followEntry(task.message.steerId) { result ->
            if (result == SteerDelivery.ENTERED) {
                scope.launch { finish(task, DeliveryStatus.DELIVERED) }
            }
        }
    }

    private suspend fun trySteer(task: DeliveryTask, active: DesktopSteer): Boolean {
        val message = task.message
        val outcome = CompletableDeferred<SteerDelivery>()
        val handoff = task.handoff ?: ProjectSteerHandoff(message.formatted)
        val submission = active.submitPeer(task.peer, message.steerId, handoff.text) { outcome.complete(it) }
        when (submission) {
            is SteerSubmission.NotActive -> return false
            is SteerSubmission.IdConflict -> {
                finish(task, DeliveryStatus.REFUSED, "This mail ID already identifies different Desktop content")
                return true
            }
            is SteerSubmission.InvalidInput, SteerSubmission.InvalidSignature -> return false
            is SteerSubmission.Handed, is SteerSubmission.Duplicate -> task.handoff = handoff
        }
        return awaitHandoff(task, active, outcome)
    }

    private suspend fun awaitHandoff(
        task: DeliveryTask,
        active: DesktopSteer,
        outcome: CompletableDeferred<SteerDelivery>,
    ): Boolean {
        val message = task.message
        while (active.status(message.steerId)?.delivery == SteerDelivery.HANDED) {
            if (settled(task)) return true
            if (task.command == MailCommand.SUBMITTED) task.waiting(QUEUED_REASON)
            withTimeoutOrNull(timing.steerStatusPollMs) { outcome.await() }
        }
        if (active.status(message.steerId)?.delivery == SteerDelivery.UNKNOWN) {
            return confirmUnknown(task)
        }
        return settled(task)
    }

    private suspend fun confirmUnknown(task: DeliveryTask): Boolean {
        val steps = maxOf(1, (timing.unknownAuditWaitMs / maxOf(1L, timing.unknownAuditStepMs)).toInt())
        repeat(steps) { idx ->
            if (settled(task)) return true
            if (task.command == MailCommand.SUBMITTED) task.waiting(QUEUED_REASON)
            if (idx + 1 < steps) waiter.wait(timing.unknownAuditStepMs)
        }
        return false
    }

    private suspend fun settled(task: DeliveryTask): Boolean {
        if (task.entered(steer)) {
            finish(task, DeliveryStatus.DELIVERED)
            return true
        }
        task.command = task.audit.check(task.handoff)
        when {
            task.command == MailCommand.STARTED -> finish(task, DeliveryStatus.DELIVERED)
            task.command == MailCommand.REJECTED ->
                finish(task, DeliveryStatus.DROPPED, "Desktop discarded the command before it started")
            task.command == MailCommand.ABSENT && isAlreadyRead(task.peer, task.msgId) -> followEntry(task)
            store != null && !liveness.isLive(task.peer, store.get(task.peer)?.cwd) ->
                finish(task, DeliveryStatus.DROPPED, ARCHIVED_REASON)
            else -> return false
        }
        return true
    }

    private suspend fun finish(task: DeliveryTask, status: DeliveryStatus, detail: String? = null) {
        task.receipt?.send(status, detail)
        // A late command can outlive both journal files and a later send may reuse its ID.
        val seq = task.message.seq ?: waitForJournal(task.peer, task.msgId)
        if (seq != null) mail()?.ackMessage(task.peer, seq)
        threads.remove(task.message)
    }

    private fun isAlreadyRead(peer: String, msgId: String): Boolean {
        val peerMail = mail() ?: return false
        val seq = peerMail.seqOfMessage(peer, msgId) ?: return false
        return seq <= peerMail.readCursor(peer)
    }

    private suspend fun waitForJournal(peer: String, msgId: String): Long? {
        val peerMail = mail() ?: return null
        repeat(JOURNAL_WAIT_ATTEMPTS) {
            peerMail.seqOfMessage(peer, msgId)?.let { return it }
            waiter.wait(JOURNAL_WAIT_STEP_MS)
        }
        return null
    }

    override fun close() {
        steer()?.projectOwners?.inbox = null
        workers.values.forEach { it.channel.close() }
        lifecycle.cancel()
    }
}
