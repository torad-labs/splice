package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val JOURNAL_WAIT_ATTEMPTS: Int = 20
private const val JOURNAL_WAIT_STEP_MS: Long = 25L
private const val PEER_STEER_DIGEST_CHARS: Int = 32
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
    public fun create(peer: String, msgId: String, senderAddress: String): DesktopPeerReceipt?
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
    private data class DeliveryTask(
        val peer: String,
        val msgId: String,
        val senderName: String,
        val text: String,
        val receipt: DesktopPeerReceipt?,
        val auditOffset: Long,
        val minTimestampMs: Long,
    )

    private data class PeerWorker(
        val channel: Channel<DeliveryTask> = Channel(Channel.UNLIMITED),
        val queuedIds: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private val liveness = DesktopProjectChatLiveness()
    private val auditCheck = DesktopChatAuditCheck()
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
        val task = DeliveryTask(peer, msgId, senderName, text, receipt, auditCheck.currentOffset(cwd), 0L)
        enqueue(task)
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
        val from = (item["from"] as? JsonObject)?.takeIf {
            JsonScalars.str(item, "auth") == "token" && JsonScalars.str(it, "check") == "registered"
        } ?: return null
        val msgId = JsonScalars.str(item, "id")?.takeIf(String::isNotBlank) ?: return null
        val senderName = JsonScalars.str(from, "name")?.takeIf(String::isNotBlank) ?: return null
        val text = JsonScalars.str(item, "text") ?: return null
        val at = JsonScalars.long(item, "at") ?: 0L
        val senderAddress = JsonScalars.str(from, "address")?.takeIf(String::isNotBlank)
        val receipt = senderAddress?.let { addr ->
            receiptFor?.let { factory ->
                DesktopPeerReceipt { status, detail ->
                    factory.create(peer, msgId, addr)?.send(status, detail)
                }
            }
        }
        return DeliveryTask(peer, msgId, senderName, text, receipt, auditOffset = 0L, minTimestampMs = at)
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
        val formatted = "Message from the session ${task.senderName}:\n\n${task.text}"
        if (settledBeforeWake(task, formatted)) return
        if (tryBusySteer(task, formatted)) return
        wakeUntilDone(task, formatted)
    }

    /** Returns true when mid-turn steer confirmed delivery; false means fall through to wake. */
    private suspend fun tryBusySteer(task: DeliveryTask, formatted: String): Boolean {
        val activeSteer = steer() ?: return false
        val steerId = steerIdFor(task.peer, task.msgId)
        val outcome = CompletableDeferred<SteerDelivery>()
        val submission = activeSteer.submitPeer(task.peer, steerId, formatted) { steerReceipt ->
            when (steerReceipt) {
                SteerDelivery.ENTERED, SteerDelivery.MISSED, SteerDelivery.UNKNOWN -> outcome.complete(steerReceipt)
                SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> Unit
            }
        }
        val finalDelivery = when (submission) {
            is SteerSubmission.Handed -> awaitSteerOutcome(activeSteer, steerId, outcome)
            is SteerSubmission.Duplicate -> resolveDuplicateSteer(activeSteer, steerId, submission.delivery)
            is SteerSubmission.NotActive,
            is SteerSubmission.IdConflict,
            is SteerSubmission.InvalidInput,
            is SteerSubmission.InvalidSignature,
            -> return false
        }
        return finishSteerDelivery(task, formatted, finalDelivery)
    }

    private suspend fun resolveDuplicateSteer(
        activeSteer: DesktopSteer,
        steerId: String,
        delivery: SteerDelivery,
    ): SteerDelivery =
        if (delivery == SteerDelivery.HANDED) {
            awaitSteerOutcome(activeSteer, steerId, outcome = null)
        } else {
            delivery
        }

    private suspend fun awaitSteerOutcome(
        activeSteer: DesktopSteer,
        steerId: String,
        outcome: CompletableDeferred<SteerDelivery>?,
    ): SteerDelivery {
        while (currentCoroutineContext().isActive) {
            val fromCallback = if (outcome != null) {
                withTimeoutOrNull(timing.steerStatusPollMs) { outcome.await() }
            } else {
                waiter.wait(timing.steerStatusPollMs)
                null
            }
            if (fromCallback != null) return fromCallback
            val current = activeSteer.status(steerId)?.delivery ?: return SteerDelivery.UNKNOWN
            if (current != SteerDelivery.HANDED) return current
        }
        return SteerDelivery.UNKNOWN
    }

    private suspend fun finishSteerDelivery(
        task: DeliveryTask,
        formatted: String,
        delivery: SteerDelivery,
    ): Boolean = when (delivery) {
        SteerDelivery.ENTERED -> {
            finishDelivered(task)
            true
        }
        SteerDelivery.UNKNOWN -> confirmUnknownInAudit(task, formatted)
        SteerDelivery.MISSED, SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> false
    }

    /** Gives `audit.jsonl` a brief window to reflect an `UNKNOWN` steer; returns false to fall through to wake. */
    private suspend fun confirmUnknownInAudit(task: DeliveryTask, formatted: String): Boolean {
        val cwd = store?.get(task.peer)?.cwd
        val steps = maxOf(1, (timing.unknownAuditWaitMs / maxOf(1L, timing.unknownAuditStepMs)).toInt())
        repeat(steps) { idx ->
            if (auditCheck.containsMessage(cwd, formatted, task.auditOffset, task.minTimestampMs)) {
                finishDelivered(task)
                return true
            }
            if (idx + 1 < steps) waiter.wait(timing.unknownAuditStepMs)
        }
        return false
    }

    private suspend fun wakeUntilDone(task: DeliveryTask, formatted: String) {
        var lastReason: String? = null
        var delayMs = timing.retryBackoffMs
        while (currentCoroutineContext().isActive) {
            if (settledBeforeWake(task, formatted)) return
            val outcome = wake.wake(task.peer, task.msgId) { reason ->
                if (reason != lastReason) {
                    lastReason = reason
                    task.receipt?.send(DeliveryStatus.HELD, reason)
                }
            }
            when (outcome) {
                WakeOutcome.Delivered -> {
                    finishDelivered(task)
                    return
                }
                is WakeOutcome.Archived -> {
                    finishArchived(task, outcome.reason)
                    return
                }
                is WakeOutcome.Waiting -> {
                    if (outcome.reason != lastReason) {
                        lastReason = outcome.reason
                        task.receipt?.send(DeliveryStatus.HELD, outcome.reason)
                    }
                    val cap = backoffCap(outcome.reason)
                    val sleepMs = minOf(delayMs, cap)
                    waiter.wait(sleepMs)
                    delayMs = minOf(cap, sleepMs * 2L)
                }
            }
        }
    }

    private fun backoffCap(reason: String): Long {
        val quiet = reason.equals("screen locked", ignoreCase = true) ||
            reason.equals("person is typing", ignoreCase = true) ||
            reason.equals("desktop is in use", ignoreCase = true)
        return if (quiet) timing.maxQuietBackoffMs else timing.maxErrorBackoffMs
    }

    private suspend fun settledBeforeWake(task: DeliveryTask, formatted: String): Boolean {
        if (isAlreadyRead(task.peer, task.msgId)) return true
        val cwd = store?.get(task.peer)?.cwd
        return when {
            store != null && !liveness.isLive(task.peer, cwd) -> {
                finishArchived(task, ARCHIVED_REASON)
                true
            }
            auditCheck.containsMessage(cwd, formatted, task.auditOffset, task.minTimestampMs) -> {
                finishDelivered(task)
                true
            }
            else -> false
        }
    }

    private suspend fun finishDelivered(task: DeliveryTask) {
        markRead(task.peer, task.msgId)
        task.receipt?.send(DeliveryStatus.DELIVERED, null)
    }

    private suspend fun finishArchived(task: DeliveryTask, reason: String) {
        markRead(task.peer, task.msgId)
        task.receipt?.send(DeliveryStatus.DROPPED, reason)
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

    private fun steerIdFor(peer: String, msgId: String): String {
        val bytes = "$peer\u0000$msgId".toByteArray(Charsets.UTF_8)
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return "peer-${hex.take(PEER_STEER_DIGEST_CHARS)}"
    }

    override fun close() {
        workers.values.forEach { it.channel.close() }
        lifecycle.cancel()
    }
}
