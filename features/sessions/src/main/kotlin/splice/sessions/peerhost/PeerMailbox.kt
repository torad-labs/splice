// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 3.3 and 7, package D): the /api/peers routes' PeerMail over package
// C's journal, outbox log and webhook client. The daemon only reads a peer's journal; the helper writes it. The daemon
// writes the outbox, because the send route is where a send happens.
package splice.sessions.peerhost

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.journal.AcknowledgedMessage
import splice.sessions.peer.journal.AcknowledgedRange
import splice.sessions.peer.journal.PROGRESS_LOG
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.journal.PeerJournalFiles
import splice.sessions.peer.journal.PeerOutboxLog
import splice.sessions.peer.journal.PeerProgressLog
import splice.sessions.peer.journal.PeerThreadTicket
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.PeerSubmission
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peer.webhook.WebhookPusher
import splice.sessions.peer.webhook.WebhookUrl
import splice.sessions.peercontrol.InboxCounts
import splice.sessions.peercontrol.InboxPage
import splice.sessions.peercontrol.PeerMail
import splice.sessions.peercontrol.PeerProgress
import splice.sessions.peercontrol.PriorSend
import splice.sessions.peercontrol.SentRecord
import splice.sessions.peercontrol.WebhookTestResult
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// why: an anchor usually exits just before its host closes the helper. Yield between attempts to take its lock.
private const val PURGE_RECHECK_MS = 25L
private const val STATUS_UNAVAILABLE = "unavailable"

private val RECEIPT_STATUS_MAP: Map<String, String> = mapOf(
    "delivered" to PeerSubmission.DELIVERED.wire,
    "held" to PeerSubmission.QUEUED.wire,
    "unconfirmed" to "unconfirmed",
    "denied" to STATUS_UNAVAILABLE,
    "refused" to STATUS_UNAVAILABLE,
    "dropped" to STATUS_UNAVAILABLE,
    "expired" to STATUS_UNAVAILABLE,
)

private val OUTCOME_STATUS_MAP: Map<String, String> = mapOf(
    "submitted" to PeerSubmission.ACCEPTED.wire,
    "failed" to STATUS_UNAVAILABLE,
    "refused" to STATUS_UNAVAILABLE,
)

public class PeerMailbox(
    private val store: PeerStore,
    /** The daemon's state folder; each peer's journal, outbox and cursors are under `peers/<name>/` in it. */
    private val stateDir: Path,
    private val log: LogSink,
    private val clock: WallClock = WallClock { System.currentTimeMillis() },
) : PeerMail {
    private val journals = ConcurrentHashMap<String, PeerJournal>()
    private val waiter = ProcessWaiter()

    override val progress: PeerProgress = object : PeerProgress {
        override fun record(name: String, entry: JsonObject) {
            PeerProgressLog(dir(name)).append(entry)
        }

        override fun records(name: String): List<JsonObject> = PeerProgressLog(dir(name)).records()
    }

    override fun inbox(name: String, after: Long, limit: Int, kinds: Set<String>): InboxPage {
        val journal = journal(name)
        val page = journal.read(after, limit, kinds)
        return InboxPage(page.items, page.next, journal.unread(), journal.readCursor())
    }

    override fun counts(name: String): InboxCounts = journal(name).counts().let { InboxCounts(it.total, it.unread) }

    override fun ack(name: String, through: Long): AcknowledgedRange = journal(name).ackThrough(through)

    override fun acknowledged(name: String): List<AcknowledgedMessage> = journal(name).acknowledged()

    override fun told(name: String, seq: Long) {
        journal(name).told(seq)
    }

    override fun threadTicket(name: String): PeerThreadTicket? = PeerJournalFiles(dir(name)).threadTicket()

    override fun recordThreadTicket(name: String, ticket: PeerThreadTicket) {
        PeerJournalFiles(dir(name)).recordThreadTicket(ticket)
    }

    override fun readCursor(name: String): Long = journal(name).readCursor()

    override fun seqOfMessage(name: String, msgId: String): Long? = journal(name).seqOfMessage(msgId)

    override fun ackMessage(name: String, seq: Long): Long = journal(name).ackMessage(seq)

    override fun sent(name: String, msgId: String): JsonObject? {
        val record = PeerOutboxLog(dir(name)).find(msgId) ?: return null
        val receipt = journal(name).receiptFor(msgId)
        return buildJsonObject {
            put("msgId", record.id)
            putJsonObject("to") {
                put("name", record.to.name)
                put("sessionId", record.to.sessionId)
            }
            put("at", record.at)
            put("outcome", record.outcome)
            put("status", RECEIPT_STATUS_MAP[receipt?.status] ?: OUTCOME_STATUS_MAP[record.outcome] ?: record.outcome)
            put("reason", receipt?.detail ?: record.detail)
            put("detail", record.detail)
            if (receipt == null) {
                put("receipt", JsonNull)
            } else {
                putJsonObject("receipt") {
                    put("status", receipt.status)
                    put("detail", receipt.detail)
                    put("at", receipt.at)
                }
            }
        }
    }

    override fun recordSend(name: String, sent: SentRecord) {
        val outcome = sent.outcome
        val (word, detail) = when (outcome) {
            is SendOutcome.Submitted ->
                (if (outcome.submission == PeerSubmission.ACCEPTED) "submitted" else outcome.submission.wire) to null
            is SendOutcome.Refused -> "refused" to outcome.reason
            is SendOutcome.Failed -> "failed" to outcome.reason
        }
        val target = PeerOutboxLog.Target(
            name = sent.to.name,
            sessionId = sent.to.sessionId,
            address = sent.to.process.messagingSocketPath?.let { "uds:$it" },
        )
        // A refused or failed send under no caller's id carried no msg_id; it still gets an id of its own.
        val id = sent.msgId ?: UUID.randomUUID().toString()
        PeerOutboxLog(dir(name)).append(
            PeerOutboxLog.Record(
                at = clock(),
                id = id,
                to = target,
                bytes = sent.bytes,
                outcome = word,
                detail = detail,
                digest = sent.digest,
                asked = sent.asked,
            ),
        )
    }

    override fun prior(name: String, msgId: String): PriorSend? = PeerOutboxLog(dir(name)).find(msgId)?.let {
        PriorSend(it.outcome, it.digest, it.to.sessionId, it.to.name, it.to.address, it.asked)
    }

    override fun lastWebhookOutcome(name: String): String? = journal(name).lastWebhookOutcome()

    override suspend fun testWebhook(name: String): WebhookTestResult {
        val config = store.get(name) ?: return WebhookTestResult(false, null, "no peer has that name")
        val wait = WebhookPusher.Wait { ms -> waiter.wait(ms) }
        return when (val attempt = WebhookPusher(config, journal(name), store.dir(name), wait, log).test()) {
            is WebhookPusher.Attempt.Pushed -> WebhookTestResult(true, attempt.httpStatus, null)
            is WebhookPusher.Attempt.Failed -> WebhookTestResult(false, attempt.httpStatus, attempt.detail)
        }
    }

    override fun webhookUrlRefusal(url: String): String? = WebhookUrl.refusal(url)

    // The helper PID is an anchor, not the host. Its exit starts the host's drain; only releasing
    // helper.lock means the last log and journal writes are done. Hold that lock through removal.
    override suspend fun purge(name: String) {
        val files = PeerStateFiles(stateDir, name)
        if (!Files.isDirectory(files.dir, LinkOption.NOFOLLOW_LINKS)) return removeMailbox(name, files.dir)
        val removed = withTimeoutOrNull(PEERS_CLOSE_WAIT_MS) {
            var held = files.tryLock()
            while (held == null) {
                waiter.wait(PURGE_RECHECK_MS)
                held = files.tryLock()
            }
            try {
                removeMailbox(name, files.dir)
            } finally {
                held.release()
            }
        }
        checkNotNull(removed) { "Peer revoked, but its helper is still closing; the mailbox was not purged" }
    }

    /** Deletes [dir] once it is out of the way: the folder leaves its name in one move, while nothing can register the
     *  name, so a peer registered after that starts with a folder and a helper.lock of its own. */
    private suspend fun removeMailbox(name: String, dir: Path) {
        var taken: Path? = null
        val free = store.whileUnregistered(name) {
            journals.remove(name)
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) taken = takeAway(dir)
        }
        check(free) { "Peer registered again; the new mailbox was not purged" }
        val folder = taken ?: return
        val paths = Files.walk(folder).use { stream -> stream.sorted(Comparator.reverseOrder()).toList() }
        paths.forEach { Files.deleteIfExists(it) }
    }

    /** Moves [dir] into a new owner-only folder beside it, whose dot no peer name has; that folder. */
    private fun takeAway(dir: Path): Path {
        val folder = Files.createTempDirectory(dir.parent, ".purged-")
        Files.move(dir, folder.resolve(dir.fileName), StandardCopyOption.ATOMIC_MOVE)
        return folder
    }

    override fun webhookChanged(name: String) {
        journal(name).resetWebhookCursor()
    }

    override fun lastActivityAt(name: String): Long? {
        val peerDir = dir(name)
        return listOf("journal.jsonl", "outbox.jsonl", "helper.json", PROGRESS_LOG)
            .map { peerDir.resolve(it) }
            .filter { Files.isRegularFile(it) }
            .mapNotNull { file ->
                Cancellables.runCatchingCancellable { Files.getLastModifiedTime(file).toMillis() }
                    .onFailure {
                        log("[peers] ${LogSafe.str(name)}: stat failed (${LogSafe.str(SafeFailureText.render(it))})\n")
                    }
                    .getOrNull()
            }
            .maxOrNull()
    }

    private fun dir(name: String): Path = PeerStateFiles(stateDir, name).dir

    private fun journal(name: String): PeerJournal = journals.computeIfAbsent(name) { PeerJournal(dir(name), log) }
}
