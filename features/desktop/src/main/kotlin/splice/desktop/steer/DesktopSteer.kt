package splice.desktop.steer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.WallClock
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

private const val STEER_STATE_VERSION: Int = 2
private const val STEER_RETENTION_MS: Long = 7L * 24L * 60L * 60L * 1000L
private const val DEFAULT_WAIT_FOR_MOD_MS: Long = 1_500L
private const val DEFAULT_POLL_SILENCE_UNKNOWN_MS: Long = 15_000L

/** Delivery state of a signed steering message, exposed by `GET /api/desktop/steer/{id}`. */
public enum class SteerDelivery(public val wire: String) {
    HANDED("handed"),
    ENTERED("entered"),
    MISSED("missed"),
    NOT_ACTIVE("not_active"),
    UNKNOWN("unknown"),
}

@Serializable
internal data class AcceptedSteer(
    val id: String,
    val target: String,
    val digest: String,
    val delivery: String,
    val updatedAtMs: Long,
    val aliases: List<String> = emptyList(),
)

@Serializable
internal data class SteerStateFile(
    val version: Int = STEER_STATE_VERSION,
    val accepted: Map<String, AcceptedSteer> = emptyMap(),
)

/** Notified when the session mod reports a terminal receipt (`entered`, `missed`, or `unknown`). */
public fun interface SteerReceiptListener {
    public operator fun invoke(delivery: SteerDelivery)
}

/** A verified steering message claimed by a live session mod for delivery via `$.prompt.submit`. */
public data class DeliveredSteer(
    public val id: String,
    public val text: String,
    public val asUser: Boolean = true,
    public val stop: Boolean = false,
)

/** Current persisted state of a steering ID, returned by `GET /api/desktop/steer/{id}`. */
public data class SteerStatus(
    public val id: String,
    public val target: String,
    public val delivery: SteerDelivery,
)

/** Result of submitting a Torad Code signed steering message via `/api/desktop/steer`. */
public sealed class SteerSubmission {
    public data class Handed(
        public val id: String,
        public val target: String,
        public val aliases: Set<String>,
    ) : SteerSubmission()

    public data class NotActive(
        public val id: String,
        public val target: String,
    ) : SteerSubmission()

    public data class Duplicate(
        public val id: String,
        public val target: String,
        public val delivery: SteerDelivery,
    ) : SteerSubmission()

    public data class IdConflict(public val id: String) : SteerSubmission()

    public data class InvalidInput(public val reason: String) : SteerSubmission()

    public data object InvalidSignature : SteerSubmission()
}

/**
 * Persistent Ed25519-verified mailbox for active Desktop project chats.
 *
 * Torad Code submits signed messages to `POST /api/desktop/steer`. Splice verifies the signature and one-time ID,
 * waits briefly for a live mod waiter (covering the gap between polls), and either hands the message to the active
 * mod (`handed`) or its independent Project owner. Only a running client may acknowledge entry.
 * The mod reports `entered`, `missed`, or `unknown` via `POST /hooks/steer/receipt`; a `handed` message stays
 * `handed` as long as the mod continues polling, and transitions to `unknown` only once polls stop without a receipt
 * for [pollSilenceUnknownMs]. Only IDs and payload digests are persisted (never message text).
 */
public class DesktopSteer(
    private val stateFile: Path,
    private val verifier: SignedSteerVerifier,
    private val paths: SignedSteerPaths? = null,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val waitForModMs: Long = DEFAULT_WAIT_FOR_MOD_MS,
    private val pollSilenceUnknownMs: Long = DEFAULT_POLL_SILENCE_UNKNOWN_MS,
    public val projects: ProjectOwners? = null,
) {
    private val lock = Any()
    private val compactJson = SpliceJson.ignoreUnknown
    private val prettyJson = SpliceJson.pretty
    private val waiters = mutableMapOf<String, CompletableDeferred<DeliveredSteer?>>()
    private val lastPollSeenMs = mutableMapOf<String, Long>()
    private val arrivalSignals = mutableListOf<Pair<Set<String>, CompletableDeferred<Unit>>>()
    private val receiptCallbacks = mutableMapOf<String, SteerReceiptListener>()

    private var state: SteerStateFile = load()

    /** Verifies [signature] for `(target, id, text)` and hands to a live mod waiter with `asUser = true`, or returns
     *  `NotActive`. Strictly for Torad Code Ed25519-signed user messages. */
    public suspend fun submit(
        target: String,
        id: String,
        text: String,
        signature: String,
    ): SteerSubmission {
        val rejected = validateSubmission(target, id, text, signature)
        if (rejected != null) return rejected
        return handToWaiter(target, id, text, asUser = true, onReceipt = null)
    }

    /** Hands an authenticated peer message to a live mod waiter with `asUser = false`, or returns `NotActive`.
     *  Never sets `asUser = true`; invokes [onReceipt] when the mod posts a terminal receipt. */
    public suspend fun submitPeer(
        target: String,
        id: String,
        text: String,
        onReceipt: SteerReceiptListener? = null,
    ): SteerSubmission {
        val rejected = when {
            target.isBlank() -> SteerSubmission.InvalidInput("target is required")
            !verifier.isValidId(id) -> SteerSubmission.InvalidInput("id must match $STEER_ID_PATTERN")
            text.trim().isEmpty() -> SteerSubmission.InvalidInput("text is required")
            else -> null
        }
        if (rejected != null) return rejected
        return handToWaiter(target, id, text, asUser = false, onReceipt = onReceipt)
    }

    private suspend fun handToWaiter(
        target: String,
        id: String,
        text: String,
        asUser: Boolean,
        onReceipt: SteerReceiptListener?,
    ): SteerSubmission {
        val item = DeliveredSteer(id, text.trim(), asUser)
        val precheck = checkExisting(id, target, payloadDigest(target, item.text))
        val retry = !asUser && precheck is SteerSubmission.Duplicate && precheck.delivery == SteerDelivery.MISSED
        if (precheck != null && !retry) return precheck
        val submission = ProjectOffer(target, item, onReceipt)
        val managed = projects?.hand(this, submission)
        return managed ?: offer(submission, paths?.resolveAliases(target) ?: setOf(target))
    }

    internal suspend fun offer(submission: ProjectOffer, aliases: Set<String>): SteerSubmission {
        val waiter = takeWaiterOrWait(aliases)
            ?: return SteerSubmission.NotActive(submission.item.id, submission.target)
        val recorded = reserve(submission, aliases)
        waiter.complete(submission.item.takeIf { recorded is SteerSubmission.Handed })
        return recorded
    }

    internal fun reserve(submission: ProjectOffer, aliases: Set<String>): SteerSubmission {
        val (id, text) = submission.item
        val target = submission.target
        val recorded = recordHanded(id, target, payloadDigest(target, text), aliases, submission.item.asUser)
        if (recorded is SteerSubmission.Handed && submission.onReceipt != null) {
            synchronized(lock) { receiptCallbacks[id] = submission.onReceipt }
        }
        return recorded
    }

    /** Looks up the current delivery state of [id]; `handed` stays `handed` while polls continue, else `unknown`. */
    public fun status(id: String): SteerStatus? {
        if (id.isBlank()) return null
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return null
            val effective = resolveDeliveryLocked(existing, now)
            return SteerStatus(existing.id, existing.target, effective)
        }
    }

    /** Match a pre-upgrade handoff against its original payload, never just its ID or the current chat title. */
    internal fun acceptedPeer(mail: DesktopProjectMail): ProjectSteerHandoff? = synchronized(lock) {
        val entry = state.accepted[mail.steerId]?.takeIf { it.target == mail.peer } ?: return null
        val text = mail.formats.firstOrNull { payloadDigest(mail.peer, it.trim()) == entry.digest } ?: return null
        // Untagged legacy prompts were indistinguishable by content. One UUID can satisfy only one handoff.
        val earlier = if (text == mail.formatted) {
            0
        } else {
            state.accepted.values.takeWhile { it.id != entry.id }.count {
                // An UNKNOWN handoff may have produced no plugin command and fallen back to wake.
                it.digest == entry.digest && it.delivery == SteerDelivery.ENTERED.wire
            }
        }
        val enteredAt = entry.updatedAtMs.takeIf { entry.delivery == SteerDelivery.ENTERED.wire }
        ProjectSteerHandoff(text, earlier, enteredAt)
    }

    /** Inbox acknowledgement stops delivery retries, but it is not a receipt for an outstanding handoff. */
    internal fun followEntry(id: String, listener: SteerReceiptListener) {
        val entered = synchronized(lock) {
            val current = state.accepted[id] ?: return
            if (current.delivery == SteerDelivery.ENTERED.wire) {
                true
            } else {
                receiptCallbacks[id] = listener
                false
            }
        }
        if (entered) listener(SteerDelivery.ENTERED)
    }

    /** A later positive receipt settles an uncertain handoff. Nothing can undo a confirmed start. */
    public fun recordReceipt(id: String, delivery: SteerDelivery): Boolean {
        if (id.isBlank() || !isTerminalReceipt(delivery)) return false
        val now = clock()
        var callback: SteerReceiptListener? = null
        val ok = synchronized(lock) {
            val existing = state.accepted[id] ?: return false
            val lateEntry = delivery == SteerDelivery.ENTERED && existing.delivery == SteerDelivery.UNKNOWN.wire
            if (existing.delivery != SteerDelivery.HANDED.wire && !lateEntry) return true
            val updated = existing.copy(delivery = delivery.wire, updatedAtMs = now)
            state = pruneAndSaveLocked(state.accepted + (id to updated), now)
            callback = if (delivery == SteerDelivery.UNKNOWN) receiptCallbacks[id] else receiptCallbacks.remove(id)
            true
        }
        callback?.invoke(delivery)
        return ok
    }

    private fun isTerminalReceipt(delivery: SteerDelivery): Boolean =
        delivery == SteerDelivery.ENTERED || delivery == SteerDelivery.MISSED || delivery == SteerDelivery.UNKNOWN

    /** Immediately removes any held long-poll waiter for [sessionId] when its main turn completes. */
    public fun markIdle(sessionId: String) {
        if (sessionId.isBlank()) return
        val removed = synchronized(lock) {
            lastPollSeenMs.remove(sessionId)
            waiters.remove(sessionId)
        }
        removed?.complete(null)
    }

    /** Whether a live session mod is currently holding a `/hooks/steer/next` request for [sessionId]. */
    public fun isListening(sessionId: String): Boolean = synchronized(lock) { sessionId in waiters }

    /**
     * Holds a long-poll request for [sessionId] up to [timeoutMs] waiting for a verified message.
     * Supersedes any older held request for the same [sessionId] (e.g. after a mod reload).
     */
    public suspend fun takeNext(sessionId: String, timeoutMs: Long = 25_000L): DeliveredSteer? {
        if (sessionId.isBlank()) return null
        val deferred = CompletableDeferred<DeliveredSteer?>()
        var superseded: CompletableDeferred<DeliveredSteer?>?
        val toNotify: List<CompletableDeferred<Unit>>
        val startedAt = clock()
        synchronized(lock) {
            lastPollSeenMs[sessionId] = startedAt
            superseded = waiters.put(sessionId, deferred)
            toNotify = arrivalSignals.filter { (aliases, _) -> sessionId in aliases }.map { it.second }
        }
        superseded?.complete(null)
        toNotify.forEach { it.complete(Unit) }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            val endedAt = clock()
            synchronized(lock) {
                if (waiters[sessionId] === deferred) {
                    waiters.remove(sessionId)
                    lastPollSeenMs[sessionId] = endedAt
                }
            }
        }
    }

    internal suspend fun takeWaiterOrWait(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? {
        val immediate = removeMatchingWaiter(aliases)
        if (immediate != null || waitForModMs <= 0L) return immediate
        val signal = CompletableDeferred<Unit>()
        val entry = aliases to signal
        synchronized(lock) {
            val found = removeMatchingWaiterLocked(aliases)
            if (found != null) return found
            arrivalSignals += entry
        }
        return try {
            withTimeoutOrNull(waitForModMs) { signal.await() }
            removeMatchingWaiter(aliases)
        } finally {
            synchronized(lock) { arrivalSignals.remove(entry) }
        }
    }

    private fun removeMatchingWaiter(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? =
        synchronized(lock) { removeMatchingWaiterLocked(aliases) }

    private fun removeMatchingWaiterLocked(aliases: Set<String>): CompletableDeferred<DeliveredSteer?>? {
        val key = aliases.firstOrNull { it in waiters } ?: return null
        lastPollSeenMs[key] = clock()
        return waiters.remove(key)
    }

    private fun checkExisting(id: String, target: String, digest: String): SteerSubmission? {
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id] ?: return null
            return if (existing.digest == digest) {
                SteerSubmission.Duplicate(id, target, resolveDeliveryLocked(existing, now))
            } else {
                SteerSubmission.IdConflict(id)
            }
        }
    }

    private fun recordHanded(
        id: String,
        target: String,
        digest: String,
        aliases: Set<String>,
        asUser: Boolean,
    ): SteerSubmission {
        val now = clock()
        synchronized(lock) {
            val existing = state.accepted[id]
            val retry = !asUser && existing?.delivery == SteerDelivery.MISSED.wire && existing.digest == digest
            if (existing != null && !retry) {
                return if (existing.digest == digest) {
                    SteerSubmission.Duplicate(id, target, resolveDeliveryLocked(existing, now))
                } else {
                    SteerSubmission.IdConflict(id)
                }
            }
            val accepted = AcceptedSteer(id, target, digest, SteerDelivery.HANDED.wire, now, aliases.toList())
            state = pruneAndSaveLocked(state.accepted + (id to accepted), now)
            return SteerSubmission.Handed(id, target, aliases)
        }
    }

    private fun resolveDeliveryLocked(entry: AcceptedSteer, nowMs: Long): SteerDelivery {
        val parsed = SteerDelivery.entries.firstOrNull { it.wire == entry.delivery } ?: SteerDelivery.UNKNOWN
        if (parsed != SteerDelivery.HANDED) return parsed
        val keys = if (entry.aliases.isNotEmpty()) entry.aliases else listOf(entry.target)
        if (keys.any { it in waiters }) return SteerDelivery.HANDED
        val lastSeen = keys.mapNotNull { lastPollSeenMs[it] }.maxOrNull() ?: entry.updatedAtMs
        return if (nowMs - lastSeen >= pollSilenceUnknownMs) SteerDelivery.UNKNOWN else SteerDelivery.HANDED
    }

    private fun validateSubmission(target: String, id: String, text: String, signature: String): SteerSubmission? =
        when {
            target.isBlank() -> SteerSubmission.InvalidInput("target is required")
            !verifier.isValidId(id) -> SteerSubmission.InvalidInput("id must match $STEER_ID_PATTERN")
            text.trim().isEmpty() -> SteerSubmission.InvalidInput("text is required")
            signature.isBlank() -> SteerSubmission.InvalidInput("signature is required")
            !verifier.verify(target, id, text, signature) -> SteerSubmission.InvalidSignature
            else -> null
        }

    private fun payloadDigest(target: String, normalizedText: String): String {
        val bytes = "$target\u0000$normalizedText".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun pruneAndSaveLocked(entries: Map<String, AcceptedSteer>, nowMs: Long): SteerStateFile {
        val cutoff = nowMs - STEER_RETENTION_MS
        val kept = entries.filterValues { it.updatedAtMs >= cutoff }
        receiptCallbacks.keys.retainAll(kept.keys)
        val next = SteerStateFile(version = STEER_STATE_VERSION, accepted = kept)
        save(next)
        return next
    }

    private fun load(): SteerStateFile {
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) return SteerStateFile()
        return try {
            compactJson.decodeFromString(SteerStateFile.serializer(), Files.readString(stateFile))
        } catch (failure: IOException) {
            HandledFailures.record("desktop.steer.load_io", failure)
            SteerStateFile()
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("desktop.steer.load_parse", failure)
            SteerStateFile()
        }
    }

    private fun save(next: SteerStateFile) {
        SecureFile.writeAtomic0600(
            stateFile,
            prettyJson.encodeToString(SteerStateFile.serializer(), next) + "\n",
        )
    }
}
