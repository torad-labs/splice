package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

/**
 * Reliable one-step delivery for peer messages sent to Desktop project chats (`dp-...`).
 *
 * Messages for each chat are processed strictly one at a time, in order. Busy chats receive messages through
 * `splice-steer` (`asUser = false`); idle, ended, or missed chats are woken through `splice-cowork wake`. Any
 * transient wait (locked screen, user typing, hanging wake) stays in `HELD` with the reason and retries automatically
 * until delivered. `DROPPED` is reported only when the chat or its space has been archived or removed. On daemon
 * startup, [startRecovery] resumes unread messages from each `dp-...` peer's journal, checking `audit.jsonl` first so
 * a message already in the chat is never sent a second time.
 */
public class DesktopPeerDirectDelivery(
    private val steer: ActiveDesktopSteer,
    private val mail: ActivePeerMail,
    private val wake: CoworkWakeRunner,
    private val log: LogSink,
    private val store: PeerStore? = null,
    private val receiptFor: RecoveredReceiptFactory? = null,
    private val retryBackoffMs: Long = DEFAULT_RETRY_BACKOFF_MS,
    private val maxRetryBackoffMs: Long = DEFAULT_MAX_RETRY_BACKOFF_MS,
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

    /** Picks up unread authenticated messages across all registered `dp-...` peers after a daemon start. */
    public fun startRecovery() {
        val peerStore = store ?: return
        scope.launch {
            Cancellables.runCatchingCancellable {
                recoverAll(peerStore)
            }.onFailure { failure ->
                HandledFailures.record("desktop.peer_direct.recover", failure)
                log("[desktop-peer] startup recovery failed: ${SafeFailureText.render(failure)}\n")
            }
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
            page.items.forEach { item -> enqueueRecovered(peer, item) }
            more = page.items.isNotEmpty() && page.next > cursor
            if (more) cursor = page.next
        }
    }

    private fun enqueueRecovered(peer: String, item: JsonObject) {
        val task = parseRecoveredTask(peer, item) ?: return
        enqueue(task)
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
        val receipt = senderAddress?.let { receiptFor?.create(peer, msgId, it) }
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
        if (isAlreadyRead(task.peer, task.msgId)) return
        val cwd = store?.get(task.peer)?.cwd
        if (!isChatLive(task.peer, cwd)) {
            finishArchived(task, ARCHIVED_REASON)
            return
        }
        val formatted = "Message from the session ${task.senderName}:\n\n${task.text}"
        if (auditCheck.containsMessage(cwd, formatted, task.auditOffset, task.minTimestampMs)) {
            finishDelivered(task)
            return
        }
        if (tryBusySteer(task, formatted, cwd)) return
        wakeUntilDone(task, formatted)
    }

    /** Returns true when mid-turn steer reached a terminal state (delivered or unconfirmed). */
    private suspend fun tryBusySteer(task: DeliveryTask, formatted: String, cwd: String?): Boolean {
        val activeSteer = steer() ?: return false
        val steerId = steerIdFor(task.peer, task.msgId)
        val outcome = CompletableDeferred<SteerDelivery>()
        val result = activeSteer.submitPeer(task.peer, steerId, formatted) { steerReceipt ->
            when (steerReceipt) {
                SteerDelivery.ENTERED, SteerDelivery.MISSED, SteerDelivery.UNKNOWN -> outcome.complete(steerReceipt)
                SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> Unit
            }
        }
        if (result is SteerSubmission.NotActive) return false
        return when (outcome.await()) {
            SteerDelivery.ENTERED -> {
                finishDelivered(task)
                true
            }
            SteerDelivery.UNKNOWN -> {
                if (auditCheck.containsMessage(cwd, formatted, task.auditOffset, task.minTimestampMs)) {
                    finishDelivered(task)
                } else {
                    task.receipt?.send(DeliveryStatus.UNCONFIRMED, "desktop chat stopped before confirming delivery")
                }
                true
            }
            SteerDelivery.MISSED, SteerDelivery.HANDED, SteerDelivery.NOT_ACTIVE -> false
        }
    }

    private suspend fun wakeUntilDone(task: DeliveryTask, formatted: String) {
        var lastReason: String? = null
        var delayMs = retryBackoffMs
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
                    waiter.wait(delayMs)
                    delayMs = minOf(maxRetryBackoffMs, delayMs * 2L)
                }
            }
        }
    }

    private suspend fun settledBeforeWake(task: DeliveryTask, formatted: String): Boolean {
        if (isAlreadyRead(task.peer, task.msgId)) return true
        val cwd = store?.get(task.peer)?.cwd
        return when {
            !isChatLive(task.peer, cwd) -> {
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

    private fun isChatLive(peer: String, cwd: String?): Boolean =
        store == null || liveness.isLive(peer, cwd)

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
