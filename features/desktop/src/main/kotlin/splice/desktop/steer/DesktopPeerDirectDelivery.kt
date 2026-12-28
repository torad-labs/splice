package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopPeerReceipt
import splice.sessions.peercontrol.DesktopProjectDelivery
import splice.sessions.peercontrol.PeerMail
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.util.concurrent.ConcurrentHashMap

private const val JOURNAL_WAIT_ATTEMPTS: Int = 20
private const val JOURNAL_WAIT_STEP_MS: Long = 25L
private const val QUEUED_REASON = "Desktop queued the message; waiting for the command to start"
private const val DEFAULT_RETRY_BACKOFF_MS: Long = 5_000L
private const val DEFAULT_MAX_RETRY_BACKOFF_MS: Long = 30_000L
private const val DEFAULT_MAX_ERROR_BACKOFF_MS: Long = 600_000L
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
    val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    val maxQuietBackoffMs: Long = DEFAULT_MAX_RETRY_BACKOFF_MS,
    val maxErrorBackoffMs: Long = DEFAULT_MAX_ERROR_BACKOFF_MS,
    val steerStatusPollMs: Long = DEFAULT_STEER_STATUS_POLL_MS,
    val unknownAuditWaitMs: Long = DEFAULT_UNKNOWN_AUDIT_WAIT_MS,
    val unknownAuditStepMs: Long = DEFAULT_UNKNOWN_AUDIT_STEP_MS,
)

/**
 * Reliable one-step delivery for peer messages sent to Desktop project chats (`dp-...`).
 *
 * Messages for each chat are processed strictly one at a time, in order. Busy chats receive messages through
 * `splice-steer` (`asUser = false`); idle, ended, or missed chats are woken through `splice-cowork wake`. Any
 * transient wait (locked screen, user typing, hanging wake) stays in `HELD` with the reason and retries automatically
 * until delivered. `DROPPED` is reported only when the chat or its space has been archived or removed. On daemon
 * startup, [startRecovery] synchronously enqueues unread messages ahead of new traffic, checking `audit.jsonl` first
 * so a message already in the chat is never sent a second time.
 */
public class DesktopPeerDirectDelivery(
    private val steer: ActiveDesktopSteer,
    private val mail: ActivePeerMail,
    private val wake: CoworkWakeRunner,
    private val log: LogSink,
    private val store: PeerStore? = null,
    private val receiptFor: RecoveredReceiptFactory? = null,
    private val timing: DesktopDeliveryTiming = DesktopDeliveryTiming(),
    private val waiter: ProcessWaiter = ProcessWaiter(),
    private val lifecycle: LifecycleScope = LifecycleScope(ProcessDispatchers().io()),
    private val scope: CoroutineScope = lifecycle,
) : DesktopProjectDelivery, AutoCloseable {
    private class DeliveryTask(
        val message: DesktopProjectMail,
        val audit: DesktopChatAuditCheck,
        val receipt: DesktopPeerReceipt?,
    ) {
        val peer = message.peer
        val msgId = message.id
        var handoff: ProjectSteerHandoff? = null
        var command = MailCommand.ABSENT
        var lastReason: String? = null

        suspend fun waiting(reason: String) {
            if (reason != lastReason) {
                receipt?.send(DeliveryStatus.HELD, reason)
                lastReason = reason
            }
        }
    }

    private data class PeerWorker(
        val channel: Channel<DeliveryTask> = Channel(Channel.UNLIMITED),
        val queuedIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private val liveness = DesktopProjectChatLiveness()
    private val journalMail = DesktopJournalMail()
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
        val peerStore = store ?: return
        Cancellables.runCatchingCancellable {
            recoverAll(peerStore)
        }.onFailure { failure ->
            HandledFailures.record("desktop.peer_direct.recover", failure)
            log("[desktop-peer] startup recovery failed: ${SafeFailureText.render(failure)}\n")
        }
    }

    /** A read cursor alone does not say whether the command started. Only return ID-bound positive evidence. */
    override fun confirmedAt(peer: String, id: String, sender: String): Long? {
        val peerMail = mail() ?: return null
        val seq = peerMail.seqOfMessage(peer, id) ?: return null
        val row = peerMail.inbox(peer, seq - 1L, 1, setOf("message")).items.singleOrNull() ?: return null
        val message = journalMail.read(peer, row)?.takeIf { it.id == id && it.sender == sender } ?: return null
        return steer()?.acceptedPeer(message)?.enteredAt
            ?: DesktopChatAuditCheck(message, store?.get(peer)?.cwd, recovering = true, 0L).deliveredWakeAt()
    }

    private fun recoverAll(peerStore: PeerStore) {
        val peerMail = mail() ?: return
        peerStore.list()
            .filter { it.name.startsWith("dp-") }
            .forEach { peer -> recoverPeer(peer.name, peerMail) }
    }

    private fun recoverPeer(peer: String, peerMail: PeerMail) {
        var cursor = peerMail.readCursor(peer)
        var more = true
        while (more) {
            val page = peerMail.inbox(peer, after = cursor, limit = RECOVERY_PAGE_SIZE, kinds = setOf("message"))
            page.items.forEach { item -> parseRecoveredTask(peer, item)?.let(::enqueue) }
            more = page.items.isNotEmpty() && page.next > cursor
            if (more) cursor = page.next
        }
    }

    private fun parseRecoveredTask(peer: String, item: JsonObject): DeliveryTask? {
        val message = journalMail.read(peer, item) ?: return null
        val at = JsonScalars.long(item, "at") ?: 0L
        val audit = DesktopChatAuditCheck(message, store?.get(peer)?.cwd, recovering = true, at)
        val from = item.getValue("from") as JsonObject
        val address = JsonScalars.str(from, "address")?.takeIf(String::isNotBlank)
        val receipt = if (address != null && receiptFor != null) {
            recoveredReceipt(message, address, receiptFor)
        } else {
            null
        }
        return DeliveryTask(message, audit, receipt)
    }

    /** Startup can reconcile an entered steer before the helper has its socket. Keep it unread until then. */
    private fun recoveredReceipt(
        message: DesktopProjectMail,
        address: String,
        factory: RecoveredReceiptFactory,
    ): DesktopPeerReceipt = DesktopPeerReceipt { status, detail ->
        var sink = factory.create(message.peer, message.id, message.sender, address)
        if (sink == null) {
            log("[desktop-peer] waiting for receipt helper for ${LogSafe.str(message.peer)}\n")
        }
        while (sink == null && store?.get(message.peer) != null) {
            waiter.wait(timing.retryBackoffMs)
            sink = factory.create(message.peer, message.id, message.sender, address)
        }
        sink?.send(status, detail)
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
                    processTask(task)
                }.onFailure { failure ->
                    HandledFailures.record("desktop.peer_direct.deliver", failure)
                    log(
                        "[desktop-peer] direct delivery failed for ${LogSafe.str(peer)}: " +
                            "${SafeFailureText.render(failure)}\n",
                    )
                }
                worker.queuedIds.remove(task.msgId)
            }
        }
    }

    private suspend fun processTask(task: DeliveryTask) {
        waitForJournal(task.peer, task.msgId)
        val active = steer()
        task.handoff = active?.acceptedPeer(task.message)
        if (settled(task)) return
        if (active != null && task.command == MailCommand.ABSENT) {
            if (!task.audit.hasWakeRecord() && tryBusySteer(task, active)) return
        }
        wakeUntilDone(task)
    }

    private suspend fun tryBusySteer(task: DeliveryTask, active: DesktopSteer): Boolean {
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
            if (idx + 1 < steps) waiter.wait(timing.unknownAuditStepMs)
        }
        return false
    }

    private suspend fun wakeUntilDone(task: DeliveryTask) {
        var delayMs = timing.retryBackoffMs
        while (!settled(task)) {
            if (task.command == MailCommand.SUBMITTED) {
                task.waiting(QUEUED_REASON)
                waiter.wait(timing.steerStatusPollMs)
                continue
            }
            val outcome = wake.wake(task.peer, task.msgId, task::waiting)
            when (outcome) {
                WakeOutcome.Delivered -> {
                    finish(task, DeliveryStatus.DELIVERED)
                    return
                }
                is WakeOutcome.Submitted -> task.audit.submitted(outcome.uuid)
                is WakeOutcome.Archived -> {
                    finish(task, DeliveryStatus.DROPPED, outcome.reason)
                    return
                }
                is WakeOutcome.Waiting -> {
                    if (settled(task)) return
                    task.waiting(outcome.reason)
                    val cap = backoffCap(outcome.reason)
                    val backoff = minOf(delayMs, cap)
                    awaitRetry(task, backoff)
                    delayMs = minOf(cap, backoff * 2L)
                }
            }
        }
    }

    /** An uncertain handoff may resolve while a wake is held for minutes. Do not wait out the wake backoff. */
    private suspend fun awaitRetry(task: DeliveryTask, backoff: Long) {
        var left = backoff
        while (left > 0L && !entered(task)) {
            val step = if (task.handoff == null) left else minOf(left, timing.steerStatusPollMs)
            waiter.wait(step)
            left -= step
        }
    }

    private fun backoffCap(reason: String): Long {
        val quiet = reason.equals("screen locked", ignoreCase = true) ||
            reason.equals("person is typing", ignoreCase = true) ||
            reason.equals("desktop is in use", ignoreCase = true)
        return if (quiet) timing.maxQuietBackoffMs else timing.maxErrorBackoffMs
    }

    private fun entered(task: DeliveryTask): Boolean = task.handoff != null &&
        steer()?.status(task.message.steerId)?.delivery == SteerDelivery.ENTERED

    private suspend fun settled(task: DeliveryTask): Boolean {
        if (entered(task)) {
            finish(task, DeliveryStatus.DELIVERED)
            return true
        }
        task.command = task.audit.check(task.handoff)
        when {
            task.command == MailCommand.STARTED -> finish(task, DeliveryStatus.DELIVERED)
            task.command == MailCommand.REJECTED ->
                finish(task, DeliveryStatus.DROPPED, "Desktop discarded the command before it started")
            task.command == MailCommand.ABSENT && isAlreadyRead(task.peer, task.msgId) -> followAcknowledged(task)
            store != null && !liveness.isLive(task.peer, store.get(task.peer)?.cwd) ->
                finish(task, DeliveryStatus.DROPPED, ARCHIVED_REASON)
            else -> return false
        }
        return true
    }

    private fun followAcknowledged(task: DeliveryTask) {
        val receipt = task.receipt ?: return
        if (task.handoff == null) return
        steer()?.followEntry(task.message.steerId) { result ->
            if (result == SteerDelivery.ENTERED) {
                scope.launch { receipt.send(DeliveryStatus.DELIVERED, null) }
            }
        }
    }

    private suspend fun finish(task: DeliveryTask, status: DeliveryStatus, detail: String? = null) {
        task.receipt?.send(status, detail)
        markRead(task.peer, task.msgId)
    }

    private fun isAlreadyRead(peer: String, msgId: String): Boolean {
        val peerMail = mail() ?: return false
        val seq = peerMail.seqOfMessage(peer, msgId) ?: return false
        return seq <= peerMail.readCursor(peer)
    }

    private suspend fun markRead(peer: String, msgId: String) {
        val peerMail = mail() ?: return
        repeat(JOURNAL_WAIT_ATTEMPTS) {
            if (peerMail.ackMessage(peer, msgId) != null) return
            waiter.wait(JOURNAL_WAIT_STEP_MS)
        }
    }

    private suspend fun waitForJournal(peer: String, msgId: String) {
        val peerMail = mail() ?: return
        repeat(JOURNAL_WAIT_ATTEMPTS) {
            if (peerMail.seqOfMessage(peer, msgId) != null) return
            waiter.wait(JOURNAL_WAIT_STEP_MS)
        }
    }

    override fun close() {
        workers.values.forEach { it.channel.close() }
        lifecycle.cancel()
    }
}
